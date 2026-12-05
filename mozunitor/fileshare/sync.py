"""文件共享阶段二：本地目录 ↔ 远端共享目录的双向同步引擎。

三方比较（base 快照 / 本地清单 / 远端清单）只做文件级同步：新文件按所在侧传输，
双侧修改产生冲突副本，删除单向传播；写入一律临时文件 + ``os.replace``。
"""
from __future__ import annotations

import errno
import fnmatch
import hashlib
import json
import os
import re
import secrets
import shutil
import stat
import threading
import time
from pathlib import Path

from .protocol import FileshareError, SYNC_META_DIR

CHUNK = 1024 * 1024
RESUME_MIN = 1024 * 1024
MODES = ("both", "pull")
PART_SUFFIX = ".mozu-part"
SCAN_INTERVAL_S = 2.0
RUN_GAP_S = 5.0
ARCHIVE_KEEP_DAYS = 30
REPARSE_FLAG = 0x400
_ILLEGAL = '\\/:*?"<>|'
_ID_RE = re.compile(r"^[0-9a-f]{6}$")
_DRIVE_RE = re.compile(r"^[A-Za-z]:")
STAT_KEYS = ("files", "bytes_in", "bytes_out", "conflicts", "deletes")
STATES = ("idle", "scanning", "transferring", "waiting", "retrying",
          "paused", "error")
MAX_ATTEMPTS = 5
BACKOFF_S = (5.0, 30.0, 120.0, 600.0)
GAP_TIERS = ((5000, 5.0), (50000, 30.0), (None, 60.0))
MANIFEST_PAGE_LIMIT = 2000
REMOTE_FETCH_ROUNDS = 5
TOMBSTONE_PAGE_LIMIT = 2000
TOMBSTONE_MAX = 200000
IGNORE_MAX = 200
PAUSE_PROBE_S = 5.0
PAUSE_WAIT_S = 15.0
BUSY_BACKOFF_S = (15.0, 30.0, 60.0, 120.0, 300.0)


class SyncError(ValueError):
    """同步任务校验或运行错误；message 直接给 UI。"""


class _SyncPaused(Exception):
    """传输中任务被暂停：中止本轮，保留断点与 xfer 记录。"""

    def __init__(self, direction: str = "", count: int = 0):
        super().__init__("任务已暂停")
        self.direction = direction
        self.count = max(0, int(count))


class _PeerPaused(Exception):
    """对端把本节点暂停了：中止本轮，等对端恢复后从断点续传。"""

    def __init__(self, direction: str = "", count: int = 0):
        super().__init__("对端已暂停同步")
        self.direction = direction
        self.count = max(0, int(count))


def _new_stats() -> dict:
    return {key: 0 for key in STAT_KEYS}


def gap_for_count(count) -> float:
    """按任务规模给出巡检间隔：≤5k → 5s，≤50k → 30s，更大 → 60s。"""
    try:
        size = max(0, int(count or 0))
    except (TypeError, ValueError):
        size = 0
    for limit, gap in GAP_TIERS:
        if limit is None or size <= limit:
            return gap
    return GAP_TIERS[-1][1]


def _is_waiting_error(exc: Exception) -> bool:
    """对端不可达（连接类）值得退避重试；其余异常按任务错误处理。"""
    if isinstance(exc, FileshareError):
        return exc.code == "E_CONN"
    if isinstance(exc, ConnectionError):
        return True
    status = getattr(exc, "status", None)          # mesh 隧道的 5xx 也算不可达
    return isinstance(status, int) and status >= 500


def _is_busy_error(exc: Exception) -> bool:
    """文件被其他程序占用：本轮跳过，按文件退避，不计任务失败。"""
    if isinstance(exc, FileshareError):
        return exc.code == "E_BUSY"
    if not isinstance(exc, OSError):
        return False
    if getattr(exc, "winerror", None) in (32, 33):
        return True
    return getattr(exc, "errno", None) in (errno.EBUSY, errno.ETXTBSY)


def _clear_readonly(path) -> None:
    """Windows 上只读目标无法被 os.replace/os.remove 覆盖，先去掉只读位。"""
    try:
        mode = os.stat(path).st_mode
        if not mode & stat.S_IWRITE:
            os.chmod(path, mode | stat.S_IWRITE)
    except OSError:
        pass


def _norm(path) -> str:
    return os.path.normcase(os.path.realpath(os.path.abspath(str(path))))


def _inside(parent: str, child: str) -> bool:
    parent = _norm(parent).rstrip("\\/")
    child = _norm(child)
    return child == parent or child.startswith(parent + os.sep)


def _clean_name(value) -> str:
    name = str(value or "").strip()
    if not (1 <= len(name) <= 32):
        raise SyncError("任务名称需 1–32 个字符")
    if any(ord(ch) < 32 for ch in name):
        raise SyncError("任务名称不能含控制字符")
    return name


def _clean_remote(value) -> str:
    """远端同步子目录：只允许 / 分隔的相对路径。"""
    text = str(value or "").strip()
    if not text:
        return ""
    if "\x00" in text or "\\" in text:
        raise SyncError("远端子目录只能使用 / 分隔的相对路径")
    if text.startswith("/") or _DRIVE_RE.match(text):
        raise SyncError("远端子目录必须是相对路径")
    parts = [part for part in text.split("/") if part]
    if any(part in (".", "..") for part in parts):
        raise SyncError("远端子目录不能包含 . 或 ..")
    if any(ord(ch) < 32 for ch in "".join(parts)):
        raise SyncError("远端子目录不能含控制字符")
    return "/".join(parts)


def _clean_ignore(value) -> list[str]:
    """排除规则：每行一条，``/`` 分隔，相对同步根；``#`` 开头为注释。"""
    if isinstance(value, str):
        rows = value.splitlines()
    elif isinstance(value, (list, tuple)):
        rows = [str(item) for item in value]
    else:
        return []
    patterns: list[str] = []
    for raw in rows:
        text = str(raw).replace("\\", "/").strip()
        if not text or text.startswith("#"):
            continue
        text = text.strip("/")[:200]
        if not text or text in patterns:
            continue
        patterns.append(text)
        if len(patterns) >= IGNORE_MAX:
            break
    return patterns


def _ignored(rel: str, patterns: tuple[str, ...]) -> bool:
    """``rel`` 是否命中排除规则；目录用 ``rel + "/"`` 匹配以便整棵剪枝。"""
    if not patterns:
        return False
    rel = rel.replace("\\", "/")
    for pattern in patterns:
        if fnmatch.fnmatchcase(rel, pattern):
            return True
    return False


def _clean_state(value, default: str = "idle") -> str:
    text = str(value or default)
    return text if text in STATES else default


def _clean_float(value) -> float:
    try:
        return max(0.0, float(value or 0))
    except (TypeError, ValueError):
        return 0.0


def _clean_label(value, fallback: str = "") -> str:
    """冲突文件名里的节点名：去掉文件系统非法字符。"""
    text = "".join(ch for ch in str(value or "")
                   if ch not in _ILLEGAL and ord(ch) >= 32).strip()
    text = text[:24]
    return text or str(fallback or "peer")[:6]


def _conflict_rel(rel: str, label: str, when: float) -> str:
    """在扩展名前插入 ``.conflict-<节点>-<时间>``。"""
    directory, _, base = rel.rpartition("/")
    dot = base.rfind(".")
    if dot > 0:
        stem, ext = base[:dot], base[dot:]
    else:
        stem, ext = base, ""
    stamp = time.strftime("%Y%m%d-%H%M%S", time.localtime(when))
    name = f"{stem}.conflict-{label}-{stamp}{ext}"
    return f"{directory}/{name}" if directory else name


def _join(prefix: str, rel: str) -> str:
    return f"{prefix}/{rel}" if prefix else rel


def _is_link(path: str) -> bool:
    if os.path.islink(path):
        return True
    try:
        st = os.lstat(path)
    except OSError:
        return True
    attrs = int(getattr(st, "st_file_attributes", 0) or 0)
    return bool(attrs & REPARSE_FLAG)


def _open_shared_read(path):
    """以允许改名/删除的方式打开本地文件，避免上传期间锁住其他程序。"""
    if os.name != "nt":
        return open(path, "rb")
    import ctypes
    import msvcrt
    from ctypes import wintypes

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    create_file = kernel32.CreateFileW
    create_file.restype = wintypes.HANDLE
    create_file.argtypes = (wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD,
                            wintypes.LPVOID, wintypes.DWORD, wintypes.DWORD,
                            wintypes.HANDLE)
    handle = create_file(str(path), 0x80000000, 0x1 | 0x2 | 0x4,
                         None, 3, 0x80, None)
    if handle in (None, ctypes.c_void_p(-1).value):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        fd = msvcrt.open_osfhandle(int(handle), os.O_RDONLY | os.O_BINARY)
    except OSError:
        kernel32.CloseHandle(handle)
        raise
    return os.fdopen(fd, "rb")


def _hash_file(path) -> str:
    digest = hashlib.sha256()
    with _open_shared_read(path) as handle:
        while True:
            chunk = handle.read(CHUNK)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


# ---------------------------------------------------------------- 任务存储
class SyncStore:
    """同步任务持久化（``.state/fileshare/sync.json``），线程安全。"""

    _UPDATABLE = {"name", "local_path", "peer_id", "peer_name", "share_id",
                  "share_name", "remote_path", "mode", "enabled", "error",
                  "last_run", "last_ok", "stats", "state", "waiting_reason",
                  "next_try", "ignore", "remote_root", "stale"}

    def __init__(self, path: Path):
        self.path = Path(path)
        self._lock = threading.RLock()
        self._tasks: list[dict] = []
        self._load()

    # ------------------------------------------------------------ 持久化
    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        rows = raw.get("tasks") if isinstance(raw, dict) else None
        if not isinstance(rows, list):
            return
        for row in rows:
            if not isinstance(row, dict):
                continue
            try:                                     # 目录缺失的任务保留，运行时记 error
                self._tasks.append(self._clean(row, check_path=False))
            except (SyncError, TypeError, ValueError):
                continue

    def _save(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_name(self.path.name + ".tmp")
        tmp.write_text(json.dumps({"version": 1, "tasks": self._tasks},
                                  ensure_ascii=False, indent=2),
                       encoding="utf-8")
        os.replace(tmp, self.path)

    def _clean(self, row: dict, *, check_path: bool) -> dict:
        sid = str(row.get("id") or "")
        if not _ID_RE.match(sid):
            raise SyncError("同步任务 id 不合法")
        name = _clean_name(row.get("name"))
        local_path = str(row.get("local_path") or "").strip()
        if not local_path or not os.path.isabs(local_path):
            raise SyncError("本地目录必须是绝对路径")
        local_path = os.path.normpath(local_path)
        if check_path and not os.path.isdir(local_path):
            raise SyncError("本地目录不存在或不是文件夹")
        peer_id = str(row.get("peer_id") or "").strip()
        share_id = str(row.get("share_id") or "").strip()
        if not peer_id or not share_id:
            raise SyncError("缺少设备 id 或共享 id")
        mode = str(row.get("mode") or "both")
        if mode not in MODES:
            raise SyncError("同步方向只能是 both 或 pull")
        stats = row.get("stats") if isinstance(row.get("stats"), dict) else {}
        clean_stats = {}
        for key in STAT_KEYS:
            try:
                clean_stats[key] = max(0, int(stats.get(key) or 0))
            except (TypeError, ValueError):
                clean_stats[key] = 0
        stale = row.get("stale") if isinstance(row.get("stale"), list) else []
        return {
            "id": sid, "name": name, "local_path": local_path,
            "peer_id": peer_id, "peer_name": str(row.get("peer_name") or "")[:64],
            "share_id": share_id, "share_name": str(row.get("share_name") or "")[:64],
            "remote_path": _clean_remote(row.get("remote_path") or ""),
            "remote_root": str(row.get("remote_root") or "")[:64],
            "stale": sorted({str(rel) for rel in stale if str(rel)}),
            "mode": mode, "enabled": bool(row.get("enabled", True)),
            "ignore": _clean_ignore(row.get("ignore")),
            "created_at": float(row.get("created_at") or time.time()),
            "last_run": float(row.get("last_run") or 0),
            "last_ok": float(row.get("last_ok") or 0),
            "error": str(row.get("error") or "")[:300],
            "state": _clean_state(row.get("state")),
            "waiting_reason": str(row.get("waiting_reason") or "")[:300],
            "next_try": _clean_float(row.get("next_try")),
            "stats": clean_stats,
        }

    def _check_overlap(self, local_path: str, ignore_id: str = "") -> None:
        for task in self._tasks:
            if task["id"] == ignore_id:
                continue
            if _inside(task["local_path"], local_path) or _inside(local_path,
                                                                  task["local_path"]):
                raise SyncError(f"本地目录与任务「{task['name']}」重叠")

    @staticmethod
    def _copy(task: dict) -> dict:
        row = dict(task)
        row["stats"] = dict(task.get("stats") or {})
        return row

    # ------------------------------------------------------------ 查询
    def list(self) -> list[dict]:
        with self._lock:
            return [self._copy(task) for task in self._tasks]

    def get(self, sid: str) -> dict | None:
        with self._lock:
            for task in self._tasks:
                if task["id"] == sid:
                    return self._copy(task)
        return None

    # ------------------------------------------------------------ 变更
    def add(self, *, name: str, local_path: str, peer_id: str, share_id: str,
            peer_name: str = "", share_name: str = "", remote_path: str = "",
            mode: str = "both", ignore=None) -> dict:
        with self._lock:
            sid = secrets.token_hex(3)
            while any(task["id"] == sid for task in self._tasks):
                sid = secrets.token_hex(3)
            row = self._clean({"id": sid, "name": name, "local_path": local_path,
                               "peer_id": peer_id, "share_id": share_id,
                               "peer_name": peer_name, "share_name": share_name,
                               "remote_path": remote_path, "mode": mode,
                               "ignore": ignore},
                              check_path=True)
            self._check_overlap(row["local_path"])
            self._tasks.append(row)
            self._save()
            return self._copy(row)

    def update(self, sid: str, **fields) -> dict:
        with self._lock:
            unknown = sorted(set(fields) - self._UPDATABLE)
            if unknown:
                raise SyncError(f"不支持修改字段：{unknown[0]}")
            for index, old in enumerate(self._tasks):
                if old["id"] != sid:
                    continue
                merged = dict(old)
                merged.update(fields)
                row = self._clean(merged, check_path="local_path" in fields)
                if "local_path" in fields:
                    self._check_overlap(row["local_path"], ignore_id=sid)
                self._tasks[index] = row
                self._save()
                return self._copy(row)
        raise SyncError("没有这个同步任务")

    def remove(self, sid: str) -> bool:
        with self._lock:
            before = len(self._tasks)
            self._tasks = [task for task in self._tasks if task["id"] != sid]
            if len(self._tasks) == before:
                return False
            self._save()
            return True


# ---------------------------------------------------------------- 同步引擎
class SyncEngine:
    """后台巡检任务并执行三方同步；单任务串行、互不并发。"""

    def __init__(self, *, state_dir: Path, store: SyncStore, client_factory, peers):
        self.state_dir = Path(state_dir)
        self.store = store
        self.client_factory = client_factory
        self.peers = peers
        self.fileshare_dir = self.state_dir / "fileshare"
        self.base_dir = self.fileshare_dir / "sync"
        self.archive_dir = self.fileshare_dir / "archive"
        self.xfer_dir = self.fileshare_dir / "xfer"
        self._lock = threading.RLock()
        self._retry: dict[str, int] = {}
        self._remote_cache: dict[str, dict] = {}
        self._tomb_cache: dict[str, dict] = {}
        self._tomb_unsupported: set[str] = set()
        self._pause_probe: dict[str, tuple[object, float, bool]] = {}
        self._scale: dict[str, int] = {}
        self._progress_map: dict[str, dict] = {}
        self._running: set[str] = set()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    # ------------------------------------------------------------ 生命周期
    def start(self) -> None:
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return
            self._stop.clear()
            self._thread = threading.Thread(target=self._loop, name="fileshare-sync",
                                            daemon=True)
            self._thread.start()
        self._cleanup_archives()

    def stop(self) -> None:
        with self._lock:
            thread, self._thread = self._thread, None
        self._stop.set()
        if thread is not None:
            thread.join(timeout=10.0)

    def _loop(self) -> None:
        while not self._stop.wait(SCAN_INTERVAL_S):
            try:
                self._tick()
            except Exception as exc:                      # noqa: BLE001 —— 调度线程不能死
                print(f"[文件共享] 同步调度异常：{type(exc).__name__}: {exc}")

    def run_now(self, task_id: str) -> None:
        """手动触发一次：绕过 next_try、清除等待态；已在运行则忽略。"""
        task = self.store.get(str(task_id))
        if task is None:
            raise SyncError("没有这个同步任务")
        if not task.get("enabled", True):
            raise SyncError("任务已暂停，请先继续同步")
        with self._lock:
            self._retry.pop(task["id"], None)
        try:
            self.store.update(task["id"], next_try=0.0, waiting_reason="")
        except (SyncError, OSError):
            pass
        if not self._claim(task["id"]):
            return
        self._spawn(task)

    def status(self) -> list[dict]:
        with self._lock:
            snapshot = {tid: dict(row) for tid, row in self._progress_map.items()}
        rows = []
        for task in self.store.list():
            row = dict(task)
            row["stats"] = dict(task.get("stats") or {})
            raw = snapshot.get(row["id"]) or {}
            progress = {key: value for key, value in raw.items()
                        if not key.startswith("_")}
            if not progress:
                progress = self._empty_progress()
            row["progress"] = progress
            state = str(row.get("state") or "idle")
            if not row.get("enabled", True) and not progress.get("running"):
                state = "paused"
            elif row.get("enabled", True) and state == "paused":
                state = "idle"
            row["state"] = state
            row["waiting_reason"] = str(row.get("waiting_reason") or "")
            row["next_try"] = float(row.get("next_try") or 0)
            resume_done = int(raw.get("_resume_done") or 0)
            resume_total = int(raw.get("_resume_total") or 0)
            row["resume"] = ({"done": resume_done, "total": resume_total}
                             if resume_total and progress.get("running") else 0)
            try:
                attempts = [int(rec.get("attempts") or 0)
                            for rec in self._load_xfer(row["id"]).values()]
                row["attempts"] = max(attempts) if attempts else 0
            except OSError:
                row["attempts"] = 0
            rows.append(row)
        return rows

    # ------------------------------------------------------------ 调度
    def _claim(self, task_id: str) -> bool:
        with self._lock:
            if task_id in self._running:
                return False
            self._running.add(task_id)
            return True

    def _unclaim(self, task_id: str) -> None:
        with self._lock:
            self._running.discard(task_id)

    def _spawn(self, task: dict) -> None:
        threading.Thread(target=self._run_claimed, args=(task,), daemon=True,
                         name=f"sync-{task['id']}").start()

    def _run_claimed(self, task: dict) -> None:
        try:
            self._execute(task)
        finally:
            self._unclaim(task["id"])

    def _task_gap(self, task_id: str) -> float:
        with self._lock:
            count = int(self._scale.get(task_id, 0) or 0)
        return gap_for_count(count)

    def _set_scale(self, task_id: str, local_count: int,
                   remote_count: int) -> None:
        with self._lock:
            self._scale[task_id] = max(int(local_count), int(remote_count))

    def _tick(self) -> None:
        now = time.time()
        for task in self.store.list():
            if not task.get("enabled", True):
                continue
            if float(task.get("next_try") or 0) > now:
                continue
            if str(task.get("state") or "") not in ("waiting", "paused"):
                gap = self._task_gap(task["id"])
                if now - float(task.get("last_run") or 0) < gap:
                    continue
            if not self._claim(task["id"]):
                continue
            self._spawn(task)


    # ------------------------------------------------------------ 单任务执行
    def _execute(self, task: dict) -> None:
        tid = str(task["id"])
        stats = _new_stats()
        for key in STAT_KEYS:
            try:
                stats[key] = max(0, int((task.get("stats") or {}).get(key) or 0))
            except (TypeError, ValueError):
                stats[key] = 0
        self._progress_begin(tid)
        base_path = self.base_dir / f"{tid}.json"
        base = self._load_base(base_path)
        xfer = self._load_xfer(tid)
        errors: list[str] = []
        max_attempts = 0
        client = None
        try:
            self._set_task_state(tid, "scanning")
            peer = self._peer(task["peer_id"])
            if peer is None:
                return self._wait_task(tid, "设备不在节点列表中")
            if not peer.get("online", True):
                return self._wait_task(tid, "设备离线")
            try:
                client = self.client_factory(peer)
            except Exception as exc:                     # noqa: BLE001 —— 连接类失败
                return self._wait_task(tid, f"连接失败：{exc}")
            share = self._share(client, task["share_id"])
            if self._remote_paused(client, tid):
                return self._wait_paused(tid)
            with self._lock:
                self._retry.pop(tid, None)
            writable = (str(share.get("access") or "") == "write"
                        and str(task.get("mode") or "both") != "pull")
            local_root = Path(str(task["local_path"]))
            if not local_root.is_dir():
                raise SyncError("本地目录不存在")
            local = self._scan_local(local_root, base, tid,
                                     tuple(task.get("ignore") or ()))
            stale = set(task.get("stale") or ())
            prev_root = str(task.get("remote_root") or "")
            remote, remote_root, remote_mode = self._scan_remote(
                client, task, base, tid, len(local))
            if (remote_root and prev_root and remote_root != prev_root
                    and writable and remote_mode == "carry"):
                stale.clear()
            stale -= set(remote)
            tombstones = self._fetch_tombstones(client, task) if writable else {}
            self._set_scale(tid, len(local), len(remote))
            plan = self._plan(task, client, local_root, local, remote,
                              base, writable, tombstones, stale)
            plan = self._rewrite_root_plan(
                plan, prev_root, remote_root,
                remote_mode, writable, local)
            if plan:
                self._set_task_state(tid, "transferring")
            self._progress(tid, total=len(plan), done=0)
            max_attempts = self._apply_plan(task, client, local_root, base, plan,
                                            stats, tid, errors, xfer, stale)
            if stale != set(task.get("stale") or ()):
                self.store.update(tid, stale=sorted(stale))
            self._save_base(base_path, base)
            self._save_xfer(tid, xfer)
            now = time.time()
            if errors:
                state = "error" if max_attempts >= MAX_ATTEMPTS else "retrying"
                self.store.update(tid, last_run=now, state=state,
                                  waiting_reason="", next_try=0.0,
                                  error=errors[-1][:300], stats=stats)
            else:
                with self._lock:
                    self._retry.pop(tid, None)
                fields = dict(last_run=now, last_ok=now, state="idle",
                              waiting_reason="", next_try=0.0, error="",
                              stats=stats)
                if remote_root:
                    fields["remote_root"] = remote_root
                self.store.update(tid, **fields)
        except _PeerPaused as exc:
            if exc.count:
                if exc.direction == "in":
                    stats["bytes_in"] += exc.count
                else:
                    stats["bytes_out"] += exc.count
                self._add_bytes(tid, exc.count)
            self._wait_paused(tid, stats)
        except _SyncPaused as exc:
            if exc.count:
                if exc.direction == "in":
                    stats["bytes_in"] += exc.count
                else:
                    stats["bytes_out"] += exc.count
                self._add_bytes(tid, exc.count)
            try:
                self.store.update(tid, state="paused", waiting_reason="",
                                  error="", next_try=0.0, stats=stats)
            except (SyncError, OSError):
                pass
        except FileshareError as exc:
            if _is_waiting_error(exc):
                self._wait_task(tid, f"连接失败：{exc}")
            else:
                self._fail_task(tid, exc)
        except SyncError as exc:
            self._fail_task(tid, exc)
        except OSError as exc:
            if _is_waiting_error(exc):
                self._wait_task(tid, f"连接失败：{exc}")
            else:
                self._fail_task(tid, exc)
        except Exception as exc:                         # noqa: BLE001 —— 单任务异常不能杀线程
            if _is_waiting_error(exc):
                self._wait_task(tid, f"连接失败：{exc}")
            else:
                self._fail_task(tid, SyncError(f"{type(exc).__name__}: {exc}"))
        finally:
            if client is not None:
                try:
                    client.close()
                except OSError:
                    pass
            self._save_xfer(tid, xfer)
            self._progress_finish(tid)

    def _fail_task(self, task_id: str, exc: Exception) -> None:
        message = str(exc) or type(exc).__name__
        try:
            self.store.update(task_id, last_run=time.time(), state="error",
                              waiting_reason="", next_try=0.0,
                              error=message[:300])
        except (SyncError, OSError):
            pass

    def _wait_task(self, task_id: str, reason: str) -> None:
        """对端不可达：等待退避重试，不写 error（5/30/120/600 秒）。"""
        with self._lock:
            step = min(int(self._retry.get(task_id, 0)), len(BACKOFF_S) - 1)
            self._retry[task_id] = min(step + 1, len(BACKOFF_S) - 1)
        now = time.time()
        try:
            self.store.update(task_id, last_run=now, state="waiting",
                              waiting_reason=reason[:300], error="",
                              next_try=now + BACKOFF_S[step])
        except (SyncError, OSError):
            pass

    def _set_task_state(self, task_id: str, state: str) -> None:
        try:
            self.store.update(task_id, state=state)
        except (SyncError, OSError):
            pass

    def _paused(self, task_id: str) -> bool:
        """任务被用户暂停（enabled=False）；读不到任务时不当作暂停。"""
        try:
            task = self.store.get(task_id)
        except (SyncError, OSError):
            return False
        return task is not None and not task.get("enabled", True)

    # ------------------------------------------------------------ 暂停传播
    def _pause_file(self) -> Path:
        return self.fileshare_dir / "sync_pause.json"

    def _write_peer_pauses(self, peers: set[str]) -> None:
        now = time.time()
        payload = {"version": 1,
                   "peers": {pid: {"paused": True, "at": now}
                             for pid in sorted(peers)}}
        path = self._pause_file()
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_name(path.name + ".tmp")
            tmp.write_text(json.dumps(payload, ensure_ascii=False), "utf-8")
            os.replace(tmp, path)
        except OSError:
            pass

    def _refresh_peer_pauses(self) -> None:
        try:
            peers = {str(row.get("peer_id") or "") for row in self.store.list()
                     if not row.get("enabled", True)}
        except (SyncError, OSError):
            return
        self._write_peer_pauses({pid for pid in peers if pid})

    def set_enabled(self, task_id: str, enabled: bool) -> dict:
        """暂停/继续任务，并把该对端写进本节点的暂停注册表。"""
        task = self.store.get(str(task_id))
        if task is None:
            raise SyncError("没有这个同步任务")
        self.store.update(task_id, enabled=bool(enabled))
        self._refresh_peer_pauses()
        return self.store.get(str(task_id)) or task

    def remove_task(self, task_id: str) -> bool:
        task = self.store.get(str(task_id))
        removed = self.store.remove(str(task_id))
        if removed and task is not None:
            self._refresh_peer_pauses()
        return removed

    def _remote_paused(self, client, task_id: str, *,
                       force: bool = False) -> bool:
        """问对端是否暂停了本节点；旧对端/网络异常按未暂停处理。"""
        now = time.time()
        with self._lock:
            rec = self._pause_probe.get(task_id)
            if (rec is not None and rec[0] is client and not force
                    and now - rec[1] < PAUSE_PROBE_S):
                return rec[2]
        try:
            paused = bool(client.sync_pause())
        except (FileshareError, OSError, AttributeError):
            paused = False
        with self._lock:
            self._pause_probe[task_id] = (client, now, paused)
        return paused

    def _wait_paused(self, task_id: str, stats: dict | None = None) -> None:
        now = time.time()
        fields = dict(last_run=now, state="waiting",
                      waiting_reason="对端已暂停同步", error="",
                      next_try=now + PAUSE_WAIT_S)
        if stats is not None:
            fields["stats"] = stats
        try:
            self.store.update(task_id, **fields)
        except (SyncError, OSError):
            pass

    def _transfer_stop(self, client, task_id: str, direction: str,
                       count: int) -> None:
        if self._paused(task_id):
            raise _SyncPaused(direction, count)
        if self._remote_paused(client, task_id):
            raise _PeerPaused(direction, count)

    def _peer(self, peer_id: str) -> dict | None:
        try:
            rows = self.peers() or []
        except Exception:                                # noqa: BLE001
            return None
        for row in rows:
            if isinstance(row, dict) and str(row.get("id")) == str(peer_id):
                return row
        return None

    def _share(self, client, share_id: str) -> dict:
        for row in client.shares():
            if str(row.get("id")) == str(share_id):
                return row
        raise SyncError("远端没有这个共享")

    # ------------------------------------------------------------ 扫描
    def _scan_local(self, root: Path, base: dict, tid: str,
                    ignore: tuple[str, ...] = ()) -> dict:
        """os.scandir 递归收集元数据；hash 只从 base 快路径复用，不在这里读内容。"""
        entries: dict[str, dict] = {}
        stack: list[tuple[str, str]] = [(str(root), "")]
        dirs = 0
        while stack:
            if dirs % 256 == 0 and self._paused(tid):
                raise _SyncPaused()
            dirs += 1
            current, prefix = stack.pop()
            try:
                with os.scandir(current) as it:
                    for item in it:
                        try:
                            if item.is_symlink():
                                continue
                            if item.is_dir(follow_symlinks=False):
                                if item.name == SYNC_META_DIR or _is_link(item.path):
                                    continue
                                rel = f"{prefix}/{item.name}" if prefix else item.name
                                if _ignored(rel + "/", ignore):
                                    continue
                                stack.append((item.path, rel))
                                continue
                            if item.name.endswith(PART_SUFFIX):
                                continue
                            st = item.stat(follow_symlinks=False)
                            if int(getattr(st, "st_file_attributes", 0) or 0) \
                                    & REPARSE_FLAG:
                                continue
                            rel = f"{prefix}/{item.name}" if prefix else item.name
                            if _ignored(rel, ignore):
                                continue
                            size, mtime_ns = int(st.st_size), int(st.st_mtime_ns)
                            prev = base.get(rel)
                            digest = ""
                            if (prev and int(prev.get("size") or 0) == size
                                    and int(prev.get("mtime_ns") or 0) == mtime_ns):
                                digest = str(prev.get("hash") or "")
                            entries[rel] = {"hash": digest, "size": size,
                                            "mtime_ns": mtime_ns}
                            self._progress(tid, phase="scan", done=len(entries))
                        except OSError:
                            continue
            except OSError:
                continue
        return entries

    def _fetch_manifest_pages(self, client, share: str, root: str, sig: str,
                              count: int, tid: str):
        rows: list[tuple[str, bool, int, int]] = []
        cursor = 0
        rounds = 0
        while True:
            if self._paused(tid):
                raise _SyncPaused()
            reply = client.manifest_page(share, root, cursor=cursor, sig=sig,
                                         limit=MANIFEST_PAGE_LIMIT)
            if reply.get("reset"):
                rounds += 1
                if rounds > REMOTE_FETCH_ROUNDS:
                    raise SyncError("远端清单频繁变化，本轮跳过")
                sig = str(reply.get("sig") or sig)
                rows = []
                cursor = 0
                self._progress(tid, phase="scan", done=0, total=count)
                continue
            page_sig = str(reply.get("sig") or sig)
            if page_sig != sig:
                rounds += 1
                if rounds > REMOTE_FETCH_ROUNDS:
                    raise SyncError("远端清单频繁变化，本轮跳过")
                sig = page_sig
                rows = []
                cursor = 0
                continue
            for item in reply.get("entries") or []:
                if not isinstance(item, dict):
                    continue
                rows.append((str(item.get("path") or ""),
                             bool(item.get("dir")),
                             int(item.get("size") or 0),
                             int(item.get("mtime_ns") or 0)))
            self._progress(tid, phase="scan", done=len(rows),
                           total=max(count, len(rows)))
            nxt = int(reply.get("next") or 0)
            if not nxt:
                return rows, sig
            cursor = nxt

    def _fetch_manifest(self, client, task: dict, tid: str):
        """sig 不变复用内存清单；变化时分页重拉，返回清单、sig 与远端根标识。"""
        share = str(task["share_id"])
        root = str(task.get("remote_path") or "")
        sig, count, root_id, root_mode = self._manifest_sig_reply(client, share,
                                                                  root)
        cached = self._remote_cache.get(tid)
        if (cached and cached.get("sig") == sig
                and int(cached.get("count") or 0) == int(count)):
            return cached["entries"], int(count), sig, root_id, root_mode
        rows, final_sig = self._fetch_manifest_pages(client, share, root, sig,
                                                     count, tid)
        with self._lock:
            epoch = int((cached or {}).get("epoch") or 0) + 1
            self._remote_cache[tid] = {"sig": final_sig, "entries": rows,
                                       "count": len(rows), "epoch": epoch,
                                       "at": time.time()}
        return rows, len(rows), final_sig, root_id, root_mode

    @staticmethod
    def _manifest_sig_reply(client, share: str, root: str):
        """读 manifest_sig 原始应答以保留 root/root_mode；旧客户端退回二元组。"""
        payload = None
        call = getattr(client, "_call", None)
        if call is not None:
            try:
                payload, _data = call("manifest_sig",
                                      {"share": share, "path": root})
            except TypeError:
                payload, _data = call("manifest_sig", share=share, path=root)
        if not isinstance(payload, dict):
            request = getattr(client, "request", None)
            if request is not None:
                reply, _data = request("manifest_sig", body=b"", share=share,
                                       path=root)
                payload = reply if isinstance(reply, dict) else None
        if not isinstance(payload, dict):
            sig, count = client.manifest_sig(share, root)
            return str(sig), int(count), "", ""
        return (str(payload.get("sig") or ""), int(payload.get("count") or 0),
                str(payload.get("root") or "")[:64],
                str(payload.get("root_mode") or "").strip().lower())

    def _scan_remote(self, client, task: dict, base: dict, tid: str,
                     scanned: int) -> tuple[dict, str, str]:
        share = str(task["share_id"])
        root = str(task.get("remote_path") or "")
        try:
            rows, count, _sig, root_id, root_mode = self._fetch_manifest(
                client, task, tid)
        except FileshareError as exc:
            if exc.code == "E_NOTFOUND":
                if base:                                 # 不把「目录消失」当成远端全删
                    raise SyncError("远端同步目录不存在，本轮跳过") from exc
                return {}, "", ""
            raise
        entries: dict[str, dict] = {}
        for path, is_dir, size, mtime_ns in rows:
            if is_dir:
                continue
            rel = path.replace("\\", "/").strip("/")
            parts = rel.split("/")
            if not rel or any(part in ("", ".", "..") for part in parts):
                continue
            if parts[-1].endswith(PART_SUFFIX):
                continue
            prev = base.get(rel)
            digest = ""
            if (prev and int(prev.get("size") or 0) == size
                    and int(prev.get("mtime_ns") or 0) == mtime_ns):
                digest = str(prev.get("hash") or "")
            entries[rel] = {"hash": digest, "size": size, "mtime_ns": mtime_ns}
            self._progress(tid, phase="scan", done=scanned + len(entries),
                           total=scanned + max(count, len(entries)))
        return entries, root_id, root_mode

    def _fetch_tombstones(self, client, task: dict) -> dict:
        """共享端归档索引里的删除记录：``{路径: {"at", "size"}}``。

        归档同时保存「覆盖前」与「删除前」的内容，但只有远端已不存在的路径
        才会查墓碑，覆盖条目因此不会误伤；同一路径取最近一次归档时间。
        """
        tid = str(task["id"])
        fetch = getattr(client, "tombstones", None)
        with self._lock:
            if fetch is None or tid in self._tomb_unsupported:
                self._tomb_unsupported.add(tid)
                return {}
            cached = dict(self._tomb_cache.get(tid) or {})
        since = float(cached.get("since") or 0)
        mapping = dict(cached.get("map") or {})
        cursor = 0
        rounds = 0
        while True:
            try:
                reply = fetch(str(task["share_id"]), since=since, cursor=cursor,
                              limit=TOMBSTONE_PAGE_LIMIT)
            except FileshareError as exc:
                if exc.code in ("E_OP", "E_UNSUPPORTED"):
                    with self._lock:
                        self._tomb_unsupported.add(tid)
                    return {}
                raise
            for row in reply.get("entries") or []:
                if not isinstance(row, dict):
                    continue
                rel = str(row.get("path") or "").replace("\\", "/").strip("/")
                at = int(row.get("at") or 0)
                if not rel or at <= 0:
                    continue
                prev = mapping.get(rel)
                if prev is None or at >= int(prev.get("at") or 0):
                    mapping[rel] = {"at": at, "size": int(row.get("size") or 0)}
            rounds += 1
            cursor = int(reply.get("next") or 0)
            if not cursor or rounds > 500:
                break
        if len(mapping) > TOMBSTONE_MAX:
            newest = sorted(mapping.items(),
                            key=lambda item: -int(item[1].get("at") or 0))
            mapping = dict(newest[:TOMBSTONE_MAX])
        last_at = max((int(value.get("at") or 0) for value in mapping.values()),
                      default=0)
        with self._lock:
            self._tomb_cache[tid] = {"since": float(last_at), "map": mapping}
        return mapping

    # ------------------------------------------------------------ 三方比较
    @staticmethod
    def _meta_same(meta: dict, ref: dict | None) -> bool:
        """size+mtime 与基准一致即视为未变（不算 hash）。"""
        return (ref is not None
                and int(meta.get("size") or 0) == int(ref.get("size") or 0)
                and int(meta.get("mtime_ns") or 0) == int(ref.get("mtime_ns") or 0))

    def _hash_local(self, entry: dict, local_root: Path, rel: str) -> str:
        digest = str(entry.get("hash") or "")
        if not digest:
            digest = _hash_file(local_root / rel.replace("/", os.sep))
            entry["hash"] = digest
        return digest

    def _hash_remote(self, client, task: dict, entry: dict, rel: str) -> str:
        digest = str(entry.get("hash") or "")
        if not digest:
            digest = client.sha256(str(task["share_id"]),
                                   _join(str(task.get("remote_path") or ""), rel))
            entry["hash"] = digest
        return digest

    def _plan(self, task: dict, client, local_root: Path, local: dict,
              remote: dict, base: dict, writable: bool,
              tombstones: dict | None = None,
              stale: set[str] | frozenset[str] = frozenset()) -> list[dict]:
        if not writable:
            return self._plan_pull(client, task, local, remote, base, stale)
        plan: list[dict] = []
        ignore = tuple(task.get("ignore") or ())
        for rel in sorted(set(local) | set(remote) | set(base)):
            if _ignored(rel, ignore) or rel in stale:
                continue
            left, right, prev = local.get(rel), remote.get(rel), base.get(rel)
            if left is not None and right is not None:
                if prev is None:
                    if int(left["size"]) != int(right["size"]):
                        plan.append(self._conflict(rel, left, right))
                    elif int(left["mtime_ns"]) == int(right["mtime_ns"]):
                        plan.append({"op": "adopt", "rel": rel,
                                     "local": left, "remote": right})
                    else:
                        lh = self._hash_local(left, local_root, rel)
                        rh = self._hash_remote(client, task, right, rel)
                        if lh == rh:
                            plan.append({"op": "adopt", "rel": rel,
                                         "local": left, "remote": right})
                        else:
                            plan.append(self._conflict(rel, left, right))
                    continue
                local_same = self._meta_same(left, prev)
                remote_same = self._meta_same(right, prev)
                if local_same and remote_same:
                    continue
                prev_hash = str(prev.get("hash") or "")
                if local_same:                           # 远端变化
                    rh = self._hash_remote(client, task, right, rel)
                    if prev_hash and rh == prev_hash:
                        plan.append({"op": "adopt", "rel": rel,
                                     "local": left, "remote": right})
                    else:
                        plan.append({"op": "pull", "rel": rel, "remote": right})
                elif remote_same:                        # 本地变化
                    lh = self._hash_local(left, local_root, rel)
                    if prev_hash and lh == prev_hash:
                        plan.append({"op": "adopt", "rel": rel,
                                     "local": left, "remote": right})
                    else:
                        plan.append({"op": "push", "rel": rel, "local": left})
                else:
                    lh = self._hash_local(left, local_root, rel)
                    rh = self._hash_remote(client, task, right, rel)
                    if lh == rh:
                        plan.append({"op": "adopt", "rel": rel,
                                     "local": left, "remote": right})
                    elif prev_hash and lh == prev_hash:
                        plan.append({"op": "pull", "rel": rel, "remote": right})
                    elif prev_hash and rh == prev_hash:
                        plan.append({"op": "push", "rel": rel, "local": left})
                    else:
                        plan.append(self._conflict(rel, left, right))
            elif left is not None:
                if prev is None:
                    tomb = (tombstones or {}).get(
                        _join(str(task.get("remote_path") or ""), rel))
                    if (tomb is not None
                            and int(left["mtime_ns"]) // 1_000_000_000
                            <= int(tomb["at"])
                            and int(left["size"]) == int(tomb["size"])):
                        plan.append({"op": "delete_local", "rel": rel})
                    elif tomb is not None:               # 删除后本地又改过：保留修改
                        plan.append({"op": "push", "rel": rel, "local": left,
                                     "conflict": True})
                    else:
                        plan.append({"op": "push", "rel": rel, "local": left})
                elif self._meta_same(left, prev):
                    plan.append({"op": "delete_local", "rel": rel, "entry": prev})
                else:
                    lh = self._hash_local(left, local_root, rel)
                    if str(prev.get("hash") or "") and lh == str(prev["hash"]):
                        plan.append({"op": "delete_local", "rel": rel,
                                     "entry": prev})
                    else:                                # 远端删除、本地修改：保留修改
                        plan.append({"op": "push", "rel": rel, "local": left,
                                     "conflict": True})
            elif right is not None:
                if prev is None:
                    plan.append({"op": "pull", "rel": rel, "remote": right})
                elif self._meta_same(right, prev):
                    plan.append({"op": "delete_remote", "rel": rel})
                else:
                    rh = self._hash_remote(client, task, right, rel)
                    if str(prev.get("hash") or "") and rh == str(prev["hash"]):
                        plan.append({"op": "delete_remote", "rel": rel})
                    else:                                # 本地删除、远端修改：保留修改
                        plan.append({"op": "pull", "rel": rel, "remote": right,
                                     "conflict": True})
            else:
                plan.append({"op": "forget", "rel": rel})
        return plan

    def _plan_pull(self, client, task: dict, local: dict, remote: dict,
                   base: dict,
                   stale: set[str] | frozenset[str] = frozenset()) -> list[dict]:
        plan: list[dict] = []
        ignore = tuple(task.get("ignore") or ())
        for rel in sorted(set(local) | set(remote) | set(base)):
            if _ignored(rel, ignore) or rel in stale:
                continue
            left, right, prev = local.get(rel), remote.get(rel), base.get(rel)
            if right is not None:
                if prev is None:
                    plan.append({"op": "pull", "rel": rel, "remote": right})
                elif self._meta_same(right, prev):
                    if left is None:
                        plan.append({"op": "pull", "rel": rel, "remote": right})
                else:
                    rh = self._hash_remote(client, task, right, rel)
                    if str(prev.get("hash") or "") and rh == str(prev["hash"]):
                        plan.append({"op": "refresh_remote", "rel": rel,
                                     "remote": right})
                    else:
                        plan.append({"op": "pull", "rel": rel, "remote": right})
            elif prev is not None:
                if left is None:
                    plan.append({"op": "forget", "rel": rel})
                elif left["size"] == int(prev.get("size") or 0) \
                        and int(left["mtime_ns"]) == int(prev.get("mtime_ns") or 0):
                    plan.append({"op": "delete_local", "rel": rel, "entry": prev})
        return plan

    @staticmethod
    def _rewrite_root_plan(plan: list[dict], prev_root: str, root: str,
                           root_mode: str, writable: bool,
                           local: dict) -> list[dict]:
        """接收目录换根时本轮不删本地：carry 改为重推，fresh 标记为不再搬运。"""
        if not plan or not root or not prev_root or prev_root == root:
            return plan
        mode = root_mode if root_mode in ("carry", "fresh") else "fresh"
        rewritten: list[dict] = []
        for action in plan:
            if action.get("op") != "delete_local":
                rewritten.append(action)
                continue
            rel = str(action.get("rel") or "")
            entry = local.get(rel)
            if mode == "carry" and writable and entry is not None:
                rewritten.append({"op": "push", "rel": rel, "local": entry})
            else:
                rewritten.append({"op": "stale", "rel": rel})
        return rewritten

    @staticmethod
    def _conflict(rel: str, left: dict, right: dict) -> dict:
        op = ("conflict_remote_win" if int(right["mtime_ns"]) > int(left["mtime_ns"])
              else "conflict_local_win")
        return {"op": op, "rel": rel, "local": left, "remote": right}

    # ------------------------------------------------------------ 执行计划
    def _apply_plan(self, task: dict, client, local_root: Path, base: dict,
                    plan: list[dict], stats: dict, tid: str,
                    errors: list[str], xfer: dict,
                    stale: set[str] | None = None) -> int:
        phases = {"push": "push", "conflict_local_win": "push", "pull": "pull",
                  "conflict_remote_win": "pull", "delete_local": "delete",
                  "delete_remote": "delete", "stale": "scan"}
        max_attempts = 0
        for index, action in enumerate(plan):
            if self._paused(tid):
                raise _SyncPaused()
            phase = phases.get(action["op"], "scan")
            self._progress(tid, phase=phase, done=index)
            record = xfer.get(action["rel"]) or {}
            if float(record.get("busy_until") or 0) > time.time():
                self._progress(tid, done=index + 1)
                continue
            try:
                if action["op"] == "stale":
                    if stale is not None:
                        stale.add(action["rel"])
                else:
                    self._apply_action(task, client, local_root, base, action, stats,
                                       tid, xfer)
                if action["rel"] in xfer:
                    self._xfer_drop(xfer, action["rel"])
                    self._save_xfer(tid, xfer)
            except _SyncPaused:
                raise
            except Exception as exc:                     # noqa: BLE001 —— 单文件失败继续
                if _is_busy_error(exc):
                    record = xfer.setdefault(action["rel"], {})
                    tries = min(int(record.get("busy_count") or 0),
                                len(BUSY_BACKOFF_S) - 1)
                    record["busy_count"] = tries + 1
                    record["busy_until"] = time.time() + BUSY_BACKOFF_S[tries]
                    self._save_xfer(tid, xfer)
                else:
                    errors.append(f"{action['rel']}：{exc}")
                    attempts = self._bump_attempts(xfer, action["rel"], action["op"])
                    max_attempts = max(max_attempts, attempts)
                    self._save_xfer(tid, xfer)
            self._progress(tid, done=index + 1, _resume_done=0, _resume_total=0)
        return max_attempts

    def _apply_action(self, task: dict, client, local_root: Path, base: dict,
                      action: dict, stats: dict, tid: str, xfer: dict) -> None:
        share = str(task["share_id"])
        root = str(task.get("remote_path") or "")
        rel = action["rel"]
        op = action["op"]
        local_file = local_root / rel.replace("/", os.sep)
        if op == "adopt":
            left, right = action["local"], action["remote"]
            digest = str(right.get("hash") or left.get("hash") or "")
            base[rel] = {"hash": digest, "size": int(right["size"]),
                         "mtime_ns": int(right["mtime_ns"])}
            if int(left.get("mtime_ns") or 0) != int(right.get("mtime_ns") or 0):
                self._align_mtime(local_file, int(left.get("mtime_ns") or 0),
                                  int(right.get("mtime_ns") or 0))
            return
        if op == "forget":
            base.pop(rel, None)
            return
        if op == "push":
            left = action["local"]
            remote_rel = _join(root, rel)
            self._ensure_remote_dirs(client, share, remote_rel)
            sent, sent_hash = self._push_file(
                client, share, remote_rel, local_file, int(left["size"]),
                str(left["hash"]), int(left["mtime_ns"]), xfer, tid, rel)
            if sent_hash and not str(left.get("hash") or ""):
                left["hash"] = sent_hash
            mtime_ns = self._remote_mtime(client, share, remote_rel,
                                          int(left["mtime_ns"]))
            self._align_mtime(local_file, int(left["mtime_ns"]), mtime_ns)
            base[rel] = {"hash": left["hash"], "size": int(left["size"]),
                         "mtime_ns": mtime_ns}
            stats["files"] += 1
            stats["bytes_out"] += sent
            if action.get("conflict"):
                stats["conflicts"] += 1
            self._add_bytes(tid, sent)
            return
        if op == "pull":
            right = action["remote"]
            remote_rel = _join(root, rel)
            got, got_hash = self._pull_file(
                client, share, remote_rel, local_file, int(right["size"]),
                int(right["mtime_ns"]), str(right["hash"]), xfer, tid, rel)
            if got_hash and not str(right.get("hash") or ""):
                right["hash"] = got_hash
            base[rel] = {"hash": right["hash"], "size": int(right["size"]),
                         "mtime_ns": int(right["mtime_ns"])}
            stats["files"] += 1
            stats["bytes_in"] += got
            if action.get("conflict"):
                stats["conflicts"] += 1
            self._add_bytes(tid, got)
            return
        if op == "refresh_remote":
            right = action["remote"]
            base[rel] = {"hash": right["hash"], "size": int(right["size"]),
                         "mtime_ns": int(right["mtime_ns"])}
            return
        if op == "delete_local":
            if local_file.exists():
                self._archive_local(str(task["id"]), rel, local_file)
                _clear_readonly(local_file)
                os.remove(local_file)
            base.pop(rel, None)
            stats["deletes"] += 1
            return
        if op == "delete_remote":
            remote_rel = _join(root, rel)
            self._archive_remote(task, client, remote_rel, rel)
            client.delete(share, remote_rel)
            base.pop(rel, None)
            stats["deletes"] += 1
            return
        if op in ("conflict_local_win", "conflict_remote_win"):
            self._apply_conflict(task, client, local_root, base, action, stats, tid)
            return
        raise SyncError(f"未知同步动作：{op}")

    # ------------------------------------------------------------ 文件传输
    def _push_file(self, client, share: str, remote_rel: str, local_file: Path,
                   size: int, sha256: str = "", mtime_ns: int = 0,
                   xfer: dict | None = None, tid: str = "",
                   rel: str = "") -> tuple[int, str]:
        """上传本地文件；返回 (本次新传字节数, 从 0 起传的完整 sha256 或 "")。"""
        start = 0
        chunk = int(getattr(client, "chunk", CHUNK) or CHUNK)
        resumable = bool(xfer is not None and rel and size > RESUME_MIN)
        if resumable:
            record = xfer.get(rel) or {}
            same = (str(record.get("dir") or "") == "up"
                    and int(record.get("size") or 0) == size)
            if same:
                if sha256:
                    same = str(record.get("sha256") or "") == sha256
                else:                                    # 懒哈希：用 size+mtime 认身份
                    same = int(record.get("mtime_ns") or 0) == int(mtime_ns)
            if same:
                try:
                    part = int(client.part(share, remote_rel))
                except Exception:                        # noqa: BLE001 —— 查不到就从头
                    part = 0
                if 0 <= part <= size:
                    start = part
            else:
                xfer.pop(rel, None)
        digest = hashlib.sha256()
        if size == 0:
            client.write(share, remote_rel, 0, 0, b"")
            if resumable:
                xfer.pop(rel, None)
            return 0, digest.hexdigest()
        if resumable:
            self._xfer_touch(xfer, rel, tid=tid, dir="up", offset=start,
                             size=size, mtime_ns=mtime_ns, sha256=sha256)
            self._progress(tid, _resume_done=start, _resume_total=size)
        if start == size:
            # 分片已完整但没来得及 rename：补一个零字节收尾写触发原子替换
            client.write(share, remote_rel, size, size, b"")
            if resumable:
                xfer.pop(rel, None)
            return 0, ""
        offset = start
        with _open_shared_read(local_file) as handle:
            handle.seek(offset)
            while offset < size:
                if tid:
                    self._transfer_stop(client, tid, "out", offset - start)
                block = handle.read(min(chunk, size - offset))
                if not block:
                    raise SyncError("本地文件在同步过程中变短")
                digest.update(block)
                client.write(share, remote_rel, offset, size, block)
                offset += len(block)
                if resumable:
                    self._xfer_touch(xfer, rel, tid=tid, dir="up", offset=offset,
                                     size=size, mtime_ns=mtime_ns, sha256=sha256)
                self._progress(tid, _resume_done=offset, _resume_total=size)
        if resumable:
            xfer.pop(rel, None)
        full = digest.hexdigest() if start == 0 else ""
        return offset - start, full

    def _pull_file(self, client, share: str, remote_rel: str, local_file: Path,
                   size: int, mtime_ns: int, sha256: str = "",
                   xfer: dict | None = None, tid: str = "",
                   rel: str = "") -> tuple[int, str]:
        """下载远端文件；返回 (本次新拉字节数, 从 0 起拉取的完整 sha256 或 "")。"""
        local_file.parent.mkdir(parents=True, exist_ok=True)
        tmp = local_file.with_name(local_file.name + PART_SUFFIX)
        start = 0
        chunk = int(getattr(client, "chunk", CHUNK) or CHUNK)
        resumable = bool(xfer is not None and rel and size > RESUME_MIN)
        if resumable:
            record = xfer.get(rel) or {}
            same = (str(record.get("dir") or "") == "down"
                    and int(record.get("size") or 0) == size
                    and int(record.get("mtime_ns") or 0) == mtime_ns)
            if same and sha256 and record.get("sha256") \
                    and str(record["sha256"]) != sha256:
                same = False
            if same:
                try:
                    part = tmp.stat().st_size if tmp.is_file() else 0
                except OSError:
                    part = 0
                if 0 <= part <= size:
                    start = part
            else:
                xfer.pop(rel, None)
            self._xfer_touch(xfer, rel, tid=tid, dir="down", offset=start,
                             size=size, mtime_ns=mtime_ns, sha256=sha256)
            self._progress(tid, _resume_done=start, _resume_total=size)
        written = start
        digest = hashlib.sha256()
        with open(tmp, "ab" if start else "wb") as handle:
            while written < size:
                if tid:
                    self._transfer_stop(client, tid, "in", written - start)
                data, _total, _eof = client.read(share, remote_rel, written,
                                                 min(chunk, size - written))
                if not data:
                    raise SyncError("远端文件提前结束")
                handle.write(data)
                digest.update(data)
                written += len(data)
                if resumable:
                    self._xfer_touch(xfer, rel, tid=tid, dir="down",
                                     offset=written, size=size,
                                     mtime_ns=mtime_ns, sha256=sha256)
                self._progress(tid, _resume_done=written, _resume_total=size)
        _clear_readonly(local_file)
        os.replace(tmp, local_file)
        if mtime_ns:
            try:
                os.utime(local_file, ns=(mtime_ns, mtime_ns))
            except OSError:
                pass
        if resumable:
            xfer.pop(rel, None)
        full = digest.hexdigest() if start == 0 else ""
        return written - start, full

    @staticmethod
    def _align_mtime(path: Path, expected_mtime_ns: int, mtime_ns: int) -> None:
        """把本地 mtime 对齐到远端写入后的值；文件在同步中变化则跳过。"""
        try:
            st = os.stat(path)
        except OSError:
            return
        if int(st.st_mtime_ns) != int(expected_mtime_ns):
            return
        try:
            os.utime(path, ns=(mtime_ns, mtime_ns))
        except OSError:
            pass

    def _remote_mtime(self, client, share: str, remote_rel: str, fallback: int) -> int:
        try:
            entry = client.stat(share, remote_rel)
            value = int(entry.get("mtime_ns") or 0)
        except (FileshareError, OSError):
            return fallback
        return value or fallback

    def _ensure_remote_dirs(self, client, share: str, remote_rel: str) -> None:
        parent = remote_rel.rsplit("/", 1)[0] if "/" in remote_rel else ""
        if not parent:
            return
        prefix = ""
        for part in parent.split("/"):
            prefix = f"{prefix}/{part}" if prefix else part
            client.mkdir(share, prefix)

    # ------------------------------------------------------------ 冲突
    def _apply_conflict(self, task: dict, client, local_root: Path, base: dict,
                        action: dict, stats: dict, tid: str) -> None:
        share = str(task["share_id"])
        root = str(task.get("remote_path") or "")
        rel = action["rel"]
        left, right = action["local"], action["remote"]
        label = _clean_label(task.get("peer_name"), str(task.get("peer_id") or ""))
        when = time.time()
        conf_rel = self._unique_conflict(client, share, root, local_root, rel,
                                         label, when)
        local_src = local_root / rel.replace("/", os.sep)
        local_conf = local_root / conf_rel.replace("/", os.sep)
        remote_rel = _join(root, rel)
        remote_conf = _join(root, conf_rel)
        self._ensure_remote_dirs(client, share, remote_conf)
        if action["op"] == "conflict_local_win":
            # 远端旧版改名为冲突副本，再把本地新版本推上去
            client.move(share, remote_rel, remote_conf)
            sent, sent_hash = self._push_file(
                client, share, remote_rel, local_src, int(left["size"]),
                str(left["hash"]), int(left["mtime_ns"]), tid=tid)
            if sent_hash and not str(left.get("hash") or ""):
                left["hash"] = sent_hash
            canonical_mtime = self._remote_mtime(client, share, remote_rel,
                                                 int(right["mtime_ns"]))
            self._align_mtime(local_src, int(left["mtime_ns"]), canonical_mtime)
            got, got_hash = self._pull_file(
                client, share, remote_conf, local_conf, int(right["size"]),
                int(right["mtime_ns"]), str(right["hash"]), tid=tid)
            if got_hash and not str(right.get("hash") or ""):
                right["hash"] = got_hash
            base[rel] = {"hash": left["hash"], "size": int(left["size"]),
                         "mtime_ns": canonical_mtime}
            base[conf_rel] = {"hash": right["hash"], "size": int(right["size"]),
                              "mtime_ns": int(right["mtime_ns"])}
        else:
            # 本地旧版改名为冲突副本，再拉远端新版本覆盖
            local_conf.parent.mkdir(parents=True, exist_ok=True)
            os.replace(local_src, local_conf)
            got, got_hash = self._pull_file(
                client, share, remote_rel, local_src, int(right["size"]),
                int(right["mtime_ns"]), str(right["hash"]), tid=tid)
            if got_hash and not str(right.get("hash") or ""):
                right["hash"] = got_hash
            sent, sent_hash = self._push_file(
                client, share, remote_conf, local_conf, int(left["size"]),
                str(left["hash"]), int(left["mtime_ns"]), tid=tid)
            if sent_hash and not str(left.get("hash") or ""):
                left["hash"] = sent_hash
            conf_mtime = self._remote_mtime(client, share, remote_conf,
                                            int(left["mtime_ns"]))
            try:
                os.utime(local_conf, ns=(conf_mtime, conf_mtime))
            except OSError:
                pass
            base[rel] = {"hash": right["hash"], "size": int(right["size"]),
                         "mtime_ns": int(right["mtime_ns"])}
            base[conf_rel] = {"hash": left["hash"], "size": int(left["size"]),
                              "mtime_ns": conf_mtime}
        stats["files"] += 2
        stats["conflicts"] += 1
        stats["bytes_out"] += sent
        stats["bytes_in"] += got
        self._add_bytes(tid, sent + got)

    def _unique_conflict(self, client, share: str, root: str, local_root: Path,
                         rel: str, label: str, when: float) -> str:
        counter = 1
        while True:
            suffix = label if counter == 1 else f"{label}-{counter}"
            candidate = _conflict_rel(rel, suffix, when)
            local_conf = local_root / candidate.replace("/", os.sep)
            if local_conf.exists():
                counter += 1
                continue
            try:
                client.stat(share, _join(root, candidate))
            except FileshareError as exc:
                if exc.code == "E_NOTFOUND":
                    return candidate
                raise
            counter += 1

    # ------------------------------------------------------------ 归档
    def _archive_local(self, task_id: str, rel: str, local_file: Path) -> None:
        target = self.archive_dir / task_id / time.strftime("%Y-%m-%d") / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            target = target.with_name(f"{target.stem}.{int(time.time() * 1000)}"
                                      f"{target.suffix}")
        shutil.copy2(local_file, target)

    def _archive_remote(self, task: dict, client, remote_rel: str, rel: str) -> None:
        """删除远端文件前，把远端内容落到本地归档，便于恢复。"""
        target = (self.archive_dir / str(task["id"]) / time.strftime("%Y-%m-%d") / rel)
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            target = target.with_name(f"{target.stem}.{int(time.time() * 1000)}"
                                      f"{target.suffix}")
        share = str(task["share_id"])
        try:
            chunk = int(getattr(client, "chunk", CHUNK) or CHUNK)
            with open(target, "wb") as handle:
                offset = 0
                while True:
                    data, _total, eof = client.read(share, remote_rel, offset, chunk)
                    if not data:
                        break
                    handle.write(data)
                    offset += len(data)
                    if eof:
                        break
        except Exception:
            try:
                target.unlink()
            except OSError:
                pass
            raise

    def _cleanup_archives(self) -> None:
        if not self.archive_dir.is_dir():
            return
        cutoff = time.time() - ARCHIVE_KEEP_DAYS * 86400
        try:
            task_dirs = list(self.archive_dir.iterdir())
        except OSError:
            return
        for task_dir in task_dirs:
            if not task_dir.is_dir():
                continue
            try:
                day_dirs = list(task_dir.iterdir())
            except OSError:
                continue
            for day_dir in day_dirs:
                if not day_dir.is_dir():
                    continue
                try:
                    when = time.mktime(time.strptime(day_dir.name, "%Y-%m-%d"))
                except (ValueError, OverflowError):
                    continue
                if when < cutoff:
                    shutil.rmtree(day_dir, ignore_errors=True)

    # ------------------------------------------------------------ xfer 续传状态
    def _load_xfer(self, task_id: str) -> dict:
        path = self.xfer_dir / f"{task_id}.json"
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}
        files = raw.get("files") if isinstance(raw, dict) else None
        if not isinstance(files, dict):
            return {}
        clean: dict[str, dict] = {}
        for rel, row in files.items():
            if not isinstance(row, dict):
                continue
            try:
                clean[str(rel)] = {
                    "dir": str(row.get("dir") or ""),
                    "offset": max(0, int(row.get("offset") or 0)),
                    "size": max(0, int(row.get("size") or 0)),
                    "mtime_ns": max(0, int(row.get("mtime_ns") or 0)),
                    "sha256": str(row.get("sha256") or ""),
                    "attempts": max(0, int(row.get("attempts") or 0)),
                    "at": float(row.get("at") or 0),
                }
            except (TypeError, ValueError):
                continue
        return clean

    def _save_xfer(self, task_id: str, files: dict) -> None:
        try:
            self.xfer_dir.mkdir(parents=True, exist_ok=True)
            path = self.xfer_dir / f"{task_id}.json"
            tmp = path.with_name(path.name + ".tmp")
            tmp.write_text(json.dumps({"files": files}, ensure_ascii=False),
                           encoding="utf-8")
            os.replace(tmp, path)
        except OSError:
            pass

    def _xfer_touch(self, files: dict, rel: str, *, tid: str = "",
                    **fields) -> dict:
        record = dict(files.get(rel) or {})
        record.setdefault("attempts", 0)
        record.update(fields)
        record["at"] = time.time()
        files[rel] = record
        if tid:
            self._save_xfer(tid, files)
        return record

    @staticmethod
    def _xfer_drop(files: dict, rel: str) -> None:
        files.pop(rel, None)

    def _bump_attempts(self, files: dict, rel: str, op: str) -> int:
        record = dict(files.get(rel) or {})
        for key, default in (("dir", "up" if op == "push" else
                             "down" if op == "pull" else ""),
                             ("offset", 0), ("size", 0), ("mtime_ns", 0),
                             ("sha256", ""), ("attempts", 0)):
            record.setdefault(key, default)
        record["attempts"] = int(record.get("attempts") or 0) + 1
        record["at"] = time.time()
        files[rel] = record
        return int(record["attempts"])

    # ------------------------------------------------------------ base 快照
    @staticmethod
    def _load_base(path: Path) -> dict:
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}
        if not isinstance(raw, dict):
            return {}
        base: dict[str, dict] = {}
        for rel, row in raw.items():
            if not isinstance(row, dict):
                continue
            digest = str(row.get("hash") or "")
            try:
                base[str(rel)] = {"hash": digest,
                                  "size": int(row.get("size") or 0),
                                  "mtime_ns": int(row.get("mtime_ns") or 0)}
            except (TypeError, ValueError):
                continue
        return base

    @staticmethod
    def _save_base(path: Path, base: dict) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_name(path.name + ".tmp")
        tmp.write_text(json.dumps(base, ensure_ascii=False, sort_keys=True),
                       encoding="utf-8")
        os.replace(tmp, path)

    # ------------------------------------------------------------ 进度
    @staticmethod
    def _empty_progress() -> dict:
        return {"running": False, "phase": "", "done": 0, "total": 0,
                "bytes": 0, "speed_bps": 0.0}

    def _progress_begin(self, task_id: str) -> None:
        with self._lock:
            self._progress_map[task_id] = {"running": True, "phase": "scan", "done": 0,
                                       "total": 0, "bytes": 0, "speed_bps": 0.0,
                                       "_started": time.monotonic(), "_bytes0": 0,
                                       "_resume_done": 0, "_resume_total": 0}

    def _progress_finish(self, task_id: str) -> None:
        with self._lock:
            row = self._progress_map.get(task_id)
            if row is not None:
                row.update({"running": False, "phase": "", "speed_bps": 0.0})

    def _progress(self, task_id: str, **fields) -> None:
        with self._lock:
            row = self._progress_map.get(task_id)
            if row is None:
                return
            row.update(fields)
            if row.get("running"):
                elapsed = max(time.monotonic() - float(row.get("_started") or 0), 0.001)
                row["speed_bps"] = round(
                    (int(row.get("bytes") or 0) - int(row.get("_bytes0") or 0))
                    / elapsed, 1)

    def _add_bytes(self, task_id: str, count: int) -> None:
        with self._lock:
            row = self._progress_map.get(task_id)
            if row is None:
                return
            row["bytes"] = int(row.get("bytes") or 0) + max(0, int(count))
            if row.get("running"):
                elapsed = max(time.monotonic() - float(row.get("_started") or 0), 0.001)
                row["speed_bps"] = round(
                    (row["bytes"] - int(row.get("_bytes0") or 0)) / elapsed, 1)


def device_client_factory(hub=None, *, timeout: float = 600.0):
    """返回 ``SyncEngine`` 的客户端工厂：每个任务经设备通道新开一个客户端。"""
    def factory(peer: dict):
        from .device_channel import DeviceFileshareClient
        return DeviceFileshareClient(peer, hub=hub, timeout=timeout)

    return factory
