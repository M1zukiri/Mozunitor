"""文件共享阶段二：本地目录 ↔ 远端共享目录的双向同步引擎。

三方比较（base 快照 / 本地清单 / 远端清单）只做文件级同步：新文件按所在侧传输，
双侧修改产生冲突副本，删除单向传播；写入一律临时文件 + ``os.replace``。
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import shutil
import threading
import time
from pathlib import Path

from .protocol import FileshareError

CHUNK = 1024 * 1024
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


class SyncError(ValueError):
    """同步任务校验或运行错误；message 直接给 UI。"""


def _new_stats() -> dict:
    return {key: 0 for key in STAT_KEYS}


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


def _hash_file(path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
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
                  "last_run", "last_ok", "stats"}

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
        return {
            "id": sid, "name": name, "local_path": local_path,
            "peer_id": peer_id, "peer_name": str(row.get("peer_name") or "")[:64],
            "share_id": share_id, "share_name": str(row.get("share_name") or "")[:64],
            "remote_path": _clean_remote(row.get("remote_path") or ""),
            "mode": mode, "enabled": bool(row.get("enabled", True)),
            "created_at": float(row.get("created_at") or time.time()),
            "last_run": float(row.get("last_run") or 0),
            "last_ok": float(row.get("last_ok") or 0),
            "error": str(row.get("error") or "")[:300],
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
            mode: str = "both") -> dict:
        with self._lock:
            sid = secrets.token_hex(3)
            while any(task["id"] == sid for task in self._tasks):
                sid = secrets.token_hex(3)
            row = self._clean({"id": sid, "name": name, "local_path": local_path,
                               "peer_id": peer_id, "share_id": share_id,
                               "peer_name": peer_name, "share_name": share_name,
                               "remote_path": remote_path, "mode": mode},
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
        self._lock = threading.RLock()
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
        """手动触发一次；已在运行则忽略。"""
        task = self.store.get(str(task_id))
        if task is None:
            raise SyncError("没有这个同步任务")
        if not self._claim(task["id"]):
            return
        self._spawn(task)

    def status(self) -> list[dict]:
        with self._lock:
            snapshot = {tid: {key: value for key, value in row.items()
                              if not key.startswith("_")}
                        for tid, row in self._progress_map.items()}
        rows = []
        for task in self.store.list():
            row = dict(task)
            row["stats"] = dict(task.get("stats") or {})
            progress = snapshot.get(row["id"])
            row["progress"] = dict(progress) if progress else self._empty_progress()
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

    def _tick(self) -> None:
        now = time.time()
        for task in self.store.list():
            if not task.get("enabled", True):
                continue
            if now - float(task.get("last_run") or 0) < RUN_GAP_S:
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
        errors: list[str] = []
        client = None
        try:
            peer = self._peer(task["peer_id"])
            if peer is None:
                raise SyncError("设备不在节点列表中")
            if not peer.get("online", True):
                raise SyncError("设备离线")
            client = self.client_factory(peer)
            share = self._share(client, task["share_id"])
            writable = (str(share.get("access") or "") == "write"
                        and str(task.get("mode") or "both") != "pull")
            local_root = Path(str(task["local_path"]))
            if not local_root.is_dir():
                raise SyncError("本地目录不存在")
            local = self._scan_local(local_root, base, tid)
            remote = self._scan_remote(client, task, base, tid, len(local))
            plan = self._plan(local, remote, base, writable)
            self._progress(tid, total=len(plan), done=0)
            self._apply_plan(task, client, local_root, base, plan, stats, tid, errors)
            self._save_base(base_path, base)
            now = time.time()
            self.store.update(tid, last_run=now,
                              last_ok=now if not errors else float(task.get("last_ok") or 0),
                              error=errors[0] if errors else "", stats=stats)
        except (SyncError, FileshareError, OSError) as exc:
            self._fail_task(tid, exc)
        except Exception as exc:                         # noqa: BLE001 —— 单任务异常不能杀线程
            self._fail_task(tid, SyncError(f"{type(exc).__name__}: {exc}"))
        finally:
            if client is not None:
                try:
                    client.close()
                except OSError:
                    pass
            self._progress_finish(tid)

    def _fail_task(self, task_id: str, exc: Exception) -> None:
        message = str(exc) or type(exc).__name__
        try:
            self.store.update(task_id, last_run=time.time(), error=message[:300])
        except (SyncError, OSError):
            pass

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
    def _scan_local(self, root: Path, base: dict, tid: str) -> dict:
        entries: dict[str, dict] = {}
        root_s = str(root)
        for current, dirs, files in os.walk(root_s):
            dirs[:] = [name for name in dirs
                       if not _is_link(os.path.join(current, name))]
            dirs.sort()
            for name in sorted(files):
                if name.endswith(PART_SUFFIX):
                    continue
                full = os.path.join(current, name)
                if _is_link(full):
                    continue
                try:
                    st = os.stat(full)
                except OSError:
                    continue
                rel = os.path.relpath(full, root_s).replace(os.sep, "/")
                size, mtime_ns = int(st.st_size), int(st.st_mtime_ns)
                prev = base.get(rel)
                if (prev and int(prev.get("size") or 0) == size
                        and int(prev.get("mtime_ns") or 0) == mtime_ns):
                    digest = str(prev.get("hash") or "")
                    if not digest:
                        digest = _hash_file(full)
                else:
                    digest = _hash_file(full)
                entries[rel] = {"hash": digest, "size": size, "mtime_ns": mtime_ns}
                self._progress(tid, phase="scan", done=len(entries))
        return entries

    def _scan_remote(self, client, task: dict, base: dict, tid: str,
                     scanned: int) -> dict:
        share = str(task["share_id"])
        root = str(task.get("remote_path") or "")
        try:
            rows, truncated = client.manifest(share, root)
        except FileshareError as exc:
            if exc.code == "E_NOTFOUND":
                if base:                                 # 不把「目录消失」当成远端全删
                    raise SyncError("远端同步目录不存在，本轮跳过") from exc
                return {}
            raise
        if truncated:
            raise SyncError("远端文件过多，清单被截断")
        entries: dict[str, dict] = {}
        for row in rows:
            rel = str(row.get("path") or "").replace("\\", "/").strip("/")
            parts = rel.split("/")
            if not rel or any(part in ("", ".", "..") for part in parts):
                continue
            if parts[-1].endswith(PART_SUFFIX):
                continue
            size = int(row.get("size") or 0)
            mtime_ns = int(row.get("mtime_ns") or 0)
            prev = base.get(rel)
            if (prev and int(prev.get("size") or 0) == size
                    and int(prev.get("mtime_ns") or 0) == mtime_ns):
                digest = str(prev.get("hash") or "")
            else:
                digest = client.sha256(share, _join(root, rel))
            entries[rel] = {"hash": digest, "size": size, "mtime_ns": mtime_ns}
            self._progress(tid, phase="scan", done=scanned + len(entries),
                           total=scanned + len(rows))
        return entries

    # ------------------------------------------------------------ 三方比较
    def _plan(self, local: dict, remote: dict, base: dict, writable: bool) -> list[dict]:
        if not writable:
            return self._plan_pull(local, remote, base)
        plan: list[dict] = []
        for rel in sorted(set(local) | set(remote) | set(base)):
            left, right, prev = local.get(rel), remote.get(rel), base.get(rel)
            if left is not None and right is not None:
                if prev is None:
                    if left["hash"] == right["hash"]:
                        plan.append({"op": "adopt", "rel": rel,
                                     "local": left, "remote": right})
                    else:
                        plan.append(self._conflict(rel, left, right))
                    continue
                local_changed = left["hash"] != str(prev.get("hash") or "")
                remote_changed = right["hash"] != str(prev.get("hash") or "")
                if not local_changed and not remote_changed:
                    continue
                if local_changed and not remote_changed:
                    plan.append({"op": "push", "rel": rel, "local": left})
                elif remote_changed and not local_changed:
                    plan.append({"op": "pull", "rel": rel, "remote": right})
                elif left["hash"] == right["hash"]:
                    plan.append({"op": "adopt", "rel": rel,
                                 "local": left, "remote": right})
                else:
                    plan.append(self._conflict(rel, left, right))
            elif left is not None:
                if prev is None:
                    plan.append({"op": "push", "rel": rel, "local": left})
                elif left["hash"] == str(prev.get("hash") or ""):
                    plan.append({"op": "delete_local", "rel": rel, "entry": prev})
                else:                                    # 远端删除、本地修改：保留修改
                    plan.append({"op": "push", "rel": rel, "local": left,
                                 "conflict": True})
            elif right is not None:
                if prev is None:
                    plan.append({"op": "pull", "rel": rel, "remote": right})
                elif right["hash"] == str(prev.get("hash") or ""):
                    plan.append({"op": "delete_remote", "rel": rel})
                else:                                    # 本地删除、远端修改：保留修改
                    plan.append({"op": "pull", "rel": rel, "remote": right,
                                 "conflict": True})
            else:
                plan.append({"op": "forget", "rel": rel})
        return plan

    def _plan_pull(self, local: dict, remote: dict, base: dict) -> list[dict]:
        plan: list[dict] = []
        for rel in sorted(set(local) | set(remote) | set(base)):
            left, right, prev = local.get(rel), remote.get(rel), base.get(rel)
            if right is not None:
                if (prev is None or left is None
                        or right["hash"] != str(prev.get("hash") or "")):
                    plan.append({"op": "pull", "rel": rel, "remote": right})
            elif prev is not None:
                if left is None:
                    plan.append({"op": "forget", "rel": rel})
                elif left["hash"] != str(prev.get("hash") or ""):
                    continue                             # 本地改动：只拉取时不处理
                else:
                    plan.append({"op": "delete_local", "rel": rel, "entry": prev})
        return plan

    @staticmethod
    def _conflict(rel: str, left: dict, right: dict) -> dict:
        op = ("conflict_remote_win" if int(right["mtime_ns"]) > int(left["mtime_ns"])
              else "conflict_local_win")
        return {"op": op, "rel": rel, "local": left, "remote": right}

    # ------------------------------------------------------------ 执行计划
    def _apply_plan(self, task: dict, client, local_root: Path, base: dict,
                    plan: list[dict], stats: dict, tid: str,
                    errors: list[str]) -> None:
        phases = {"push": "push", "conflict_local_win": "push", "pull": "pull",
                  "conflict_remote_win": "pull", "delete_local": "delete",
                  "delete_remote": "delete"}
        for index, action in enumerate(plan):
            phase = phases.get(action["op"], "scan")
            self._progress(tid, phase=phase, done=index)
            try:
                self._apply_action(task, client, local_root, base, action, stats, tid)
            except Exception as exc:                     # noqa: BLE001 —— 单文件失败继续
                errors.append(f"{action['rel']}：{exc}")
            self._progress(tid, done=index + 1)

    def _apply_action(self, task: dict, client, local_root: Path, base: dict,
                      action: dict, stats: dict, tid: str) -> None:
        share = str(task["share_id"])
        root = str(task.get("remote_path") or "")
        rel = action["rel"]
        op = action["op"]
        local_file = local_root / rel.replace("/", os.sep)
        if op == "adopt":
            right = action["remote"]
            base[rel] = {"hash": right["hash"], "size": int(right["size"]),
                         "mtime_ns": int(right["mtime_ns"])}
            return
        if op == "forget":
            base.pop(rel, None)
            return
        if op == "push":
            left = action["local"]
            remote_rel = _join(root, rel)
            self._ensure_remote_dirs(client, share, remote_rel)
            sent = self._push_file(client, share, remote_rel, local_file,
                                   int(left["size"]))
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
            got = self._pull_file(client, share, remote_rel, local_file,
                                  int(right["size"]), int(right["mtime_ns"]))
            base[rel] = {"hash": right["hash"], "size": int(right["size"]),
                         "mtime_ns": int(right["mtime_ns"])}
            stats["files"] += 1
            stats["bytes_in"] += got
            if action.get("conflict"):
                stats["conflicts"] += 1
            self._add_bytes(tid, got)
            return
        if op == "delete_local":
            if local_file.exists():
                self._archive_local(str(task["id"]), rel, local_file)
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
                   size: int) -> int:
        if size == 0:
            client.write(share, remote_rel, 0, 0, b"")
            return 0
        offset = 0
        with open(local_file, "rb") as handle:
            while offset < size:
                block = handle.read(min(CHUNK, size - offset))
                if not block:
                    raise SyncError("本地文件在同步过程中变短")
                client.write(share, remote_rel, offset, size, block)
                offset += len(block)
        return offset

    def _pull_file(self, client, share: str, remote_rel: str, local_file: Path,
                   size: int, mtime_ns: int) -> int:
        local_file.parent.mkdir(parents=True, exist_ok=True)
        tmp = local_file.with_name(local_file.name + PART_SUFFIX)
        written = 0
        try:
            with open(tmp, "wb") as handle:
                while written < size:
                    data, _total, _eof = client.read(share, remote_rel, written,
                                                     min(CHUNK, size - written))
                    if not data:
                        raise SyncError("远端文件提前结束")
                    handle.write(data)
                    written += len(data)
            os.replace(tmp, local_file)
        except Exception:
            try:
                tmp.unlink()
            except OSError:
                pass
            raise
        if mtime_ns:
            try:
                os.utime(local_file, ns=(mtime_ns, mtime_ns))
            except OSError:
                pass
        return written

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
            sent = self._push_file(client, share, remote_rel, local_src,
                                   int(left["size"]))
            canonical_mtime = self._remote_mtime(client, share, remote_rel,
                                                 int(right["mtime_ns"]))
            self._align_mtime(local_src, int(left["mtime_ns"]), canonical_mtime)
            got = self._pull_file(client, share, remote_conf, local_conf,
                                  int(right["size"]), int(right["mtime_ns"]))
            base[rel] = {"hash": left["hash"], "size": int(left["size"]),
                         "mtime_ns": canonical_mtime}
            base[conf_rel] = {"hash": right["hash"], "size": int(right["size"]),
                              "mtime_ns": int(right["mtime_ns"])}
        else:
            # 本地旧版改名为冲突副本，再拉远端新版本覆盖
            local_conf.parent.mkdir(parents=True, exist_ok=True)
            os.replace(local_src, local_conf)
            got = self._pull_file(client, share, remote_rel, local_src,
                                  int(right["size"]), int(right["mtime_ns"]))
            sent = self._push_file(client, share, remote_conf, local_conf,
                                   int(left["size"]))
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
            with open(target, "wb") as handle:
                offset = 0
                while True:
                    data, _total, eof = client.read(share, remote_rel, offset, CHUNK)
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
            if not digest:
                continue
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
                                       "_started": time.monotonic(), "_bytes0": 0}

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
