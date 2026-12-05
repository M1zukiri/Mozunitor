"""隧道文件协议 ``mozf1``：共享端在 mesh 隧道上直接提供目录与文件访问。

帧格式：一行 UTF-8 JSON 头 + ``\\n``，可选的二进制体长度由头部的 ``body`` 声明。
服务端只信任调用方给出的共享 id 与相对路径，一切路径解析交 :class:`ShareStore`。
"""
from __future__ import annotations

import hashlib
import json
import os
import socket
import stat
import threading
import time
from pathlib import Path

from .shares import ShareError, ShareStore

PROTO = 1
MAX_HEADER = 8 * 1024 * 1024          # 分页清单单页最多 2 万条，头部需放宽
MAX_CHUNK = 4 * 1024 * 1024
MAX_LIST = 5000
WRITE_OPS = {"write", "mkdir", "move", "delete"}
PART_SUFFIX = ".mozu-part"
REPARSE_FLAG = 0x400
# 其他同步器（Resilio 等）的元数据目录，不参与本机文件同步。
SYNC_META_DIR = ".sync"
MANIFEST_TTL_S = 30.0
MANIFEST_PAGE_DEFAULT = 2000
MANIFEST_PAGE_MAX = 20000
MANIFEST_OLD_LIMIT = 20000
MANIFEST_CACHE_MAX = 4
TOMBSTONE_PAGE_LIMIT = 2000
TOMBSTONE_PAGE_MAX = 5000
TOMBSTONE_TTL_S = 20.0
SYNC_PAUSE_FILE = "sync_pause.json"


class FileshareError(RuntimeError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def _read_exact(reader, size: int) -> bytes:
    data = reader.read(size)
    if data is None or len(data) != size:
        raise FileshareError("E_IO", "连接提前结束")
    return data


def _err(code: str, message: str) -> dict:
    return {"ok": False, "code": code, "error": message}



# ---------------------------------------------------------------- 递归快照缓存
_MANIFEST_LOCK = threading.Lock()
_MANIFEST_CACHE: dict[tuple[str, str], dict] = {}
_SHARE_EPOCH: dict[str, int] = {}
_TOMB_LOCK = threading.Lock()
_TOMB_CACHE: dict[tuple[str, str], dict] = {}


def _tombstone_rows(state_dir, share_id: str) -> list[dict]:
    """共享归档索引去重后的删除候选，按路径排序（分页稳定）。

    归档同时含「覆盖前」与「删除前」的内容；这里不区分，由调用方只在
    远端已不存在的路径上使用，覆盖记录因此不会误伤。
    """
    key = (str(state_dir), str(share_id))
    now = time.time()
    with _TOMB_LOCK:
        record = _TOMB_CACHE.get(key)
        if record is not None and now - float(record.get("at") or 0) < TOMBSTONE_TTL_S:
            return record["rows"]
    from .snapshot import archive_entries
    best: dict[str, tuple[int, int]] = {}
    for row in archive_entries(Path(state_dir), share_id):
        path = str(row.get("path") or "").replace("\\", "/").strip("/")
        at = int(row.get("at") or 0)
        if not path or at <= 0:
            continue
        prev = best.get(path)
        if prev is None or at > prev[0]:
            best[path] = (at, int(row.get("size") or 0))
    rows = [{"path": path, "at": at, "size": size}
            for path, (at, size) in sorted(best.items(),
                                           key=lambda item: item[0].lower())]
    with _TOMB_LOCK:
        if len(_TOMB_CACHE) > 8:
            _TOMB_CACHE.clear()
        _TOMB_CACHE[key] = {"at": now, "rows": rows}
    return rows


def _manifest_key(share_id: str, rel: str) -> tuple[str, str]:
    parts = [part for part in str(rel or "").split("/") if part]
    return str(share_id), "/".join(parts)


def _invalidate_manifest(share_id: str) -> None:
    """共享发生写/删/建目录/移动后调用：epoch 自增并丢弃该共享的快照。"""
    sid = str(share_id)
    with _MANIFEST_LOCK:
        _SHARE_EPOCH[sid] = int(_SHARE_EPOCH.get(sid, 0)) + 1
        for key in [key for key in _MANIFEST_CACHE if key[0] == sid]:
            _MANIFEST_CACHE.pop(key, None)


def _walk_manifest(target: str) -> list[tuple[str, bool, int, int]]:
    """递归元数据快照：条目 (path, dir, size, mtime_ns)；含空目录。"""
    rows: list[tuple[str, bool, int, int]] = []
    stack: list[tuple[str, str]] = [(target, "")]
    while stack:
        current, prefix = stack.pop()
        try:
            with os.scandir(current) as it:
                for item in it:
                    try:
                        if item.is_symlink():
                            continue
                        if item.is_dir(follow_symlinks=False):
                            if item.name == SYNC_META_DIR:
                                continue
                            st = item.stat(follow_symlinks=False)
                            if int(getattr(st, "st_file_attributes", 0) or 0) \
                                    & REPARSE_FLAG:
                                continue
                            rel = f"{prefix}/{item.name}" if prefix else item.name
                            rows.append((rel, True, 0, 0))
                            stack.append((item.path, rel))
                            continue
                        if item.name.endswith(PART_SUFFIX):
                            continue
                        st = item.stat(follow_symlinks=False)
                        if int(getattr(st, "st_file_attributes", 0) or 0) \
                                & REPARSE_FLAG:
                            continue
                        rel = f"{prefix}/{item.name}" if prefix else item.name
                        rows.append((rel, False, int(st.st_size),
                                     int(st.st_mtime_ns)))
                    except OSError:
                        continue
        except OSError:
            continue
    rows.sort(key=lambda row: row[0])
    return rows


def _manifest_digest(entries: list[tuple[str, bool, int, int]]) -> str:
    hasher = hashlib.sha256()
    for path, _is_dir, size, mtime_ns in entries:
        hasher.update(path.encode("utf-8", "surrogatepass"))
        hasher.update(b"\0")
        hasher.update(str(size).encode("ascii", "replace"))
        hasher.update(b"\0")
        hasher.update(str(mtime_ns).encode("ascii", "replace"))
        hasher.update(b"\n")
    return hasher.hexdigest()


def _manifest_record(share: dict, target: str, rel: str) -> dict:
    """取 (share,path) 的快照；epoch 变了或超过 TTL 就重建。"""
    sid = str(share.get("id") or "")
    key = _manifest_key(sid, rel)
    while True:
        with _MANIFEST_LOCK:
            epoch = int(_SHARE_EPOCH.get(sid, 0))
            record = _MANIFEST_CACHE.get(key)
            if (record is not None and record.get("epoch") == epoch
                    and time.time() - float(record.get("built_at") or 0)
                    <= MANIFEST_TTL_S):
                return record
        entries = _walk_manifest(target)
        built_at = time.time()
        record = {"entries": entries, "sig": _manifest_digest(entries),
                  "epoch": epoch, "built_at": built_at,
                  "count": len(entries)}
        with _MANIFEST_LOCK:
            if int(_SHARE_EPOCH.get(sid, 0)) != epoch:
                continue                                   # 构建期间有写入，重来
            _MANIFEST_CACHE[key] = record
            if len(_MANIFEST_CACHE) > MANIFEST_CACHE_MAX:
                stale = [k for k, v in _MANIFEST_CACHE.items()
                         if time.time() - float(v.get("built_at") or 0)
                         > MANIFEST_TTL_S * 4]
                for k in stale:
                    _MANIFEST_CACHE.pop(k, None)
            return record


# ---------------------------------------------------------------- 服务端
def _paused_peers(state_dir) -> set[str]:
    """本节点暂停了哪些对端：``.state/fileshare/sync_pause.json`` 里的 peer id。"""
    path = Path(state_dir) / "fileshare" / SYNC_PAUSE_FILE
    try:
        data = json.loads(path.read_text("utf-8"))
    except (OSError, ValueError):
        return set()
    peers = data.get("peers") if isinstance(data, dict) else None
    if not isinstance(peers, dict):
        return set()
    return {str(key) for key, row in peers.items()
            if isinstance(row, dict) and row.get("paused", True)}


def _dispatch(req: dict, store: ShareStore, peer_id: str, node: dict,
              archive=None, state_dir=None) -> tuple[dict, bytes]:
    op = str(req.get("op") or "")
    if op == "hello":
        return {"ok": True, "proto": PROTO, "fileshare": 1, "node": node}, b""
    if op == "shares":
        return {"ok": True, "shares": store.public_list()}, b""
    if op not in ("list", "stat", "read", "write", "mkdir", "move", "delete", "hash",
                  "manifest", "manifest_sig", "manifest_page", "part",
                  "tombstones", "sync_pause"):
        raise FileshareError("E_OP", f"未知操作：{op}")

    if op == "sync_pause":
        if state_dir is None:
            raise FileshareError("E_OP", "该节点未启用暂停传播")
        return {"ok": True, "paused": peer_id in _paused_peers(state_dir)}, b""

    share, target = store.resolve(str(req.get("share") or ""), str(req.get("path") or ""))
    rel = str(req.get("path") or "")
    readonly = share["access"] != "write"
    if readonly and op in WRITE_OPS:
        raise FileshareError("E_READONLY", "该共享是只读的")

    if op == "tombstones":
        if state_dir is None:
            raise FileshareError("E_OP", "该节点未启用删除记忆")
        since = float(req.get("since") or 0)
        rows = [row for row in _tombstone_rows(state_dir, str(share["id"]))
                if int(row["at"]) >= since]
        total = len(rows)
        cursor = max(0, int(req.get("cursor") or 0))
        if cursor > total:
            cursor = total
        limit = int(req.get("limit") or TOMBSTONE_PAGE_LIMIT)
        if not (1 <= limit <= TOMBSTONE_PAGE_MAX):
            raise FileshareError("E_LIMIT", "分页条数超限")
        chunk = rows[cursor:cursor + limit]
        nxt = cursor + len(chunk)
        if nxt >= total:
            nxt = 0
        return {"ok": True, "entries": chunk, "next": int(nxt),
                "total": int(total)}, b""

    if op == "part":
        part_path = target + PART_SUFFIX
        offset = os.path.getsize(part_path) if os.path.isfile(part_path) else 0
        return {"ok": True, "offset": int(offset)}, b""

    if op in ("manifest_sig", "manifest_page"):
        if not os.path.isdir(target):
            raise FileshareError("E_NOTFOUND", "目录不存在")
        record = _manifest_record(share, target, rel)
        if op == "manifest_sig":
            return {"ok": True, "sig": record["sig"],
                    "count": int(record["count"])}, b""
        limit = int(req.get("limit") or MANIFEST_PAGE_DEFAULT)
        if not (1 <= limit <= MANIFEST_PAGE_MAX):
            raise FileshareError("E_LIMIT", "分页条数超限")
        want = str(req.get("sig") or "")
        if want and want != record["sig"]:
            return {"ok": False, "reset": True, "sig": record["sig"]}, b""
        rows = record["entries"]
        total = len(rows)
        cursor = max(0, int(req.get("cursor") or 0))
        if cursor > total:
            cursor = total
        chunk = rows[cursor:cursor + limit]
        entries = [{"path": path, "dir": bool(is_dir), "size": int(size),
                    "mtime_ns": int(mtime_ns)}
                   for path, is_dir, size, mtime_ns in chunk]
        nxt = cursor + len(chunk)
        if nxt >= total:
            nxt = 0
        return {"ok": True, "entries": entries, "sig": record["sig"],
                "next": int(nxt)}, b""

    if op == "manifest":
        if not os.path.isdir(target):
            raise FileshareError("E_NOTFOUND", "目录不存在")
        limit = int(req.get("limit") or MANIFEST_OLD_LIMIT)
        if not (1 <= limit <= MANIFEST_OLD_LIMIT):
            raise FileshareError("E_LIMIT", "清单条数超限")
        rows: list[dict] = []
        truncated = False
        for root, dirs, files in os.walk(target):
            dirs[:] = [d for d in dirs if d != SYNC_META_DIR
                       and not os.path.islink(os.path.join(root, d))]
            for name in files:
                full = os.path.join(root, name)
                if os.path.islink(full):
                    continue
                try:
                    st = os.stat(full)
                except OSError:
                    continue
                rows.append({"path": os.path.relpath(full, target).replace(os.sep, "/"),
                             "dir": False, "size": int(st.st_size),
                             "mtime_ns": int(st.st_mtime_ns)})
                if len(rows) >= limit:
                    truncated = True
                    break
            if truncated:
                break
        rows.sort(key=lambda r: r["path"].lower())
        return {"ok": True, "entries": rows, "truncated": truncated}, b""

    if op == "list":
        if not os.path.isdir(target):
            raise FileshareError("E_NOTFOUND", "目录不存在")
        rows = []
        with os.scandir(target) as it:
            for entry in it:
                if len(rows) >= MAX_LIST:
                    break
                try:
                    st = entry.stat(follow_symlinks=False)
                except OSError:
                    continue
                is_dir = entry.is_dir(follow_symlinks=False)
                if entry.is_symlink():
                    continue
                rows.append({"name": entry.name, "dir": is_dir,
                             "size": 0 if is_dir else int(st.st_size),
                             "mtime_ns": int(st.st_mtime_ns)})
        rows.sort(key=lambda r: (not r["dir"], r["name"].lower()))
        return {"ok": True, "entries": rows}, b""

    if op == "stat":
        if not os.path.exists(target):
            raise FileshareError("E_NOTFOUND", "路径不存在")
        st = os.stat(target)
        is_dir = os.path.isdir(target)
        return {"ok": True, "entry": {"name": os.path.basename(target), "dir": is_dir,
                                      "size": 0 if is_dir else int(st.st_size),
                                      "mtime_ns": int(st.st_mtime_ns)}}, b""

    if op == "read":
        if not os.path.isfile(target):
            raise FileshareError("E_NOTFOUND", "文件不存在")
        offset = max(0, int(req.get("offset") or 0))
        size = int(req.get("len") or MAX_CHUNK)
        if not (1 <= size <= MAX_CHUNK):
            raise FileshareError("E_LIMIT", "读取长度超限")
        total = os.path.getsize(target)
        with open(target, "rb") as f:
            f.seek(offset)
            data = f.read(size)
        return {"ok": True, "body": len(data), "size": total,
                "eof": offset + len(data) >= total}, data

    if op == "write":
        body = req.get("_body") or b""
        offset = max(0, int(req.get("offset") or 0))
        total = max(0, int(req.get("total") or 0))
        if total and offset + len(body) > total:
            raise FileshareError("E_LIMIT", "写入超出声明长度")
        parent = os.path.dirname(target)
        if parent and not os.path.isdir(parent):
            raise FileshareError("E_NOTFOUND", "目标目录不存在")
        if offset == 0 and os.path.exists(target):
            _archive_safe(archive, share, rel)
        part = target + PART_SUFFIX
        if offset == 0:
            with open(part, "wb"):
                pass
        with open(part, "r+b") as f:
            f.seek(offset)
            f.write(body)
        empty = offset == 0 and total == 0 and not body
        done = empty or (bool(total) and offset + len(body) >= total)
        if done:
            _clear_readonly(target)
            os.replace(part, target)
            _invalidate_manifest(share["id"])
        return {"ok": True, "offset": offset + len(body), "done": done}, b""

    if op == "mkdir":
        os.makedirs(target, exist_ok=True)
        _invalidate_manifest(share["id"])
        return {"ok": True}, b""

    if op == "move":
        dst_share, dst = store.resolve(share["id"], str(req.get("to") or ""))
        if dst_share["access"] != "write":
            raise FileshareError("E_READONLY", "目标共享是只读的")
        if not os.path.exists(target):
            raise FileshareError("E_NOTFOUND", "源路径不存在")
        parent = os.path.dirname(dst)
        if parent and not os.path.isdir(parent):
            raise FileshareError("E_NOTFOUND", "目标目录不存在")
        if os.path.exists(dst):
            _archive_safe(archive, dst_share, str(req.get("to") or ""))
        _clear_readonly(dst)
        os.replace(target, dst)
        _invalidate_manifest(share["id"])
        return {"ok": True}, b""

    if op == "delete":
        if os.path.exists(target):
            _archive_safe(archive, share, rel, link=True)
        if os.path.isdir(target):
            os.rmdir(target)
        else:
            _clear_readonly(target)
            os.remove(target)
        _invalidate_manifest(share["id"])
        return {"ok": True}, b""

    if op == "hash":
        if not os.path.isfile(target):
            raise FileshareError("E_NOTFOUND", "文件不存在")
        digest = hashlib.sha256()
        size = 0
        with open(target, "rb") as f:
            while True:
                chunk = f.read(MAX_CHUNK)
                if not chunk:
                    break
                digest.update(chunk)
                size += len(chunk)
        return {"ok": True, "sha256": digest.hexdigest(), "size": size}, b""
    raise FileshareError("E_OP", "未知操作")


def serve_connection(conn: socket.socket, *, store: ShareStore, peer_id: str,
                     node: dict, audit=None, archive=None, state_dir=None,
                     timeout: float = 300.0) -> None:
    """在一条已升级的隧道连接上跑协议，直到对端关闭或超时。"""
    conn.settimeout(timeout)
    reader = conn.makefile("rb")
    try:
        while True:
            line = reader.readline(MAX_HEADER + 1)
            if not line:
                break
            if len(line) > MAX_HEADER:
                break
            try:
                req = json.loads(line.decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                _send(conn, _err("E_IO", "请求头不是合法 JSON"))
                break
            if not isinstance(req, dict):
                _send(conn, _err("E_IO", "请求头不是 JSON 对象"))
                break
            size = int(req.get("body") or 0)
            if size < 0 or size > 64 * 1024 * 1024:
                _send(conn, _err("E_LIMIT", "请求体过大"))
                break
            req["_body"] = _read_exact(reader, size) if size else b""
            try:
                reply, body = _dispatch(req, store, peer_id, node, archive,
                                        state_dir)
            except ShareError as exc:
                reply, body = _err("E_TRAVERSAL", str(exc)), b""
            except FileshareError as exc:
                reply, body = _err(exc.code, exc.message), b""
            except FileNotFoundError:
                reply, body = _err("E_NOTFOUND", "路径不存在"), b""
            except PermissionError as exc:
                if getattr(exc, "winerror", None) in (32, 33):
                    reply, body = _err("E_BUSY", "文件被占用"), b""
                else:
                    reply, body = _err("E_IO", "没有权限"), b""
            except OSError as exc:
                reply, body = _err("E_IO", f"{type(exc).__name__}: {exc}"), b""
            if audit is not None:
                try:
                    audit(str(req.get("op") or ""), str(req.get("share") or ""),
                          bool(reply.get("ok")))
                except Exception:                      # noqa: BLE001 —— 审计不能打断协议
                    pass
            if body:
                reply["body"] = len(body)
            if not _send(conn, reply, body):
                break
    finally:
        try:
            reader.close()
        except OSError:
            pass


def _invalidate_tombstones(share_id: str) -> None:
    share_id = str(share_id or "")
    if not share_id:
        return
    with _TOMB_LOCK:
        for key in [item for item in _TOMB_CACHE if item[1] == share_id]:
            _TOMB_CACHE.pop(key, None)


def _clear_readonly(path: str) -> None:
    """Windows 上只读目标无法被替换/删除，先去掉只读位。"""
    try:
        st = os.stat(path)
        if not st.st_mode & stat.S_IWRITE:
            os.chmod(path, st.st_mode | stat.S_IWRITE)
    except OSError:
        pass


def _archive_safe(callback, share: dict, rel: str, *, link: bool = False) -> None:
    """覆盖/删除前通知共享级归档；归档失败不能影响协议主流程。"""
    if callback is None:
        return
    try:
        callback(share, str(rel), link=link)
    except Exception:                              # noqa: BLE001 —— 归档尽力而为
        pass
    _invalidate_tombstones(str(share.get("id") or ""))


def _send(conn: socket.socket, reply: dict, body: bytes = b"") -> bool:
    raw = json.dumps(reply, ensure_ascii=False).encode("utf-8") + b"\n"
    try:
        conn.sendall(raw)
        if body:
            conn.sendall(body)
        return True
    except OSError:
        return False


# ---------------------------------------------------------------- 客户端
class FileshareClient:
    """复用一条隧道连接；断线自动重连一次。opener(peer) 返回已升级的 socket。"""

    chunk = MAX_CHUNK

    def __init__(self, peer: dict, opener, timeout: float = 600.0):
        self.peer = peer
        self._opener = opener
        self._timeout = timeout
        self._sock: socket.socket | None = None
        self._reader = None

    def close(self) -> None:
        for obj in (self._reader, self._sock):
            try:
                obj.close()
            except (AttributeError, OSError):
                pass
        self._reader = None
        self._sock = None

    def _connect(self) -> None:
        sock = self._opener(self.peer)
        sock.settimeout(self._timeout)
        self._sock = sock
        self._reader = sock.makefile("rb")

    def _exchange(self, op: str, *, body: bytes = b"",
                  **params) -> tuple[dict, bytes]:
        """发一次请求并读响应；ok=false 也原样返回（分页 reset 需要）。"""
        header = {"v": PROTO, "op": op, **params}
        if body:
            header["body"] = len(body)
        raw = json.dumps(header, ensure_ascii=False).encode("utf-8") + b"\n"
        last: Exception | None = None
        for attempt in (0, 1):
            try:
                if self._sock is None:
                    self._connect()
                self._sock.sendall(raw)
                if body:
                    self._sock.sendall(body)
                line = self._reader.readline(MAX_HEADER + 1)
                if not line:
                    raise OSError("隧道已关闭")
                reply = json.loads(line.decode("utf-8"))
                size = int(reply.get("body") or 0)
                data = _read_exact(self._reader, size) if size else b""
                if not isinstance(reply, dict):
                    raise ValueError("响应不是 JSON 对象")
                return reply, data
            except (OSError, ValueError) as exc:
                last = exc
                self.close()
                if attempt == 1:
                    break
        raise FileshareError("E_CONN", f"隧道不可用：{last}")

    def request(self, op: str, *, body: bytes = b"", **params) -> tuple[dict, bytes]:
        reply, data = self._exchange(op, body=body, **params)
        if not reply.get("ok"):
            raise FileshareError(str(reply.get("code") or "E_IO"),
                                 str(reply.get("error") or "请求失败"))
        return reply, data

    # ------------------------------------------------------------ 便捷封装
    def hello(self) -> dict:
        reply, _ = self.request("hello")
        return reply

    def shares(self) -> list[dict]:
        reply, _ = self.request("shares")
        return [s for s in (reply.get("shares") or []) if isinstance(s, dict)]

    def list_dir(self, share: str, path: str) -> list[dict]:
        reply, _ = self.request("list", share=share, path=path)
        return [e for e in (reply.get("entries") or []) if isinstance(e, dict)]

    def manifest(self, share: str, path: str = "") -> tuple[list[dict], bool]:
        """递归清单（阶段二同步用）；返回 (entries, truncated)。"""
        reply, _ = self.request("manifest", share=share, path=path)
        rows = [e for e in (reply.get("entries") or []) if isinstance(e, dict)]
        return rows, bool(reply.get("truncated"))

    def manifest_sig(self, share: str, path: str = "") -> tuple[str, int]:
        """递归快照签名与条目数（含目录）。"""
        reply, _ = self.request("manifest_sig", share=share, path=path)
        return str(reply.get("sig") or ""), int(reply.get("count") or 0)

    def manifest_page(self, share: str, path: str = "", cursor: int = 0,
                      sig: str | None = None, limit: int = 2000) -> dict:
        """分页清单；返回原始响应（ok=false + reset 表 cache 失效需从头拉）。"""
        params = {"share": share, "path": path, "cursor": int(cursor),
                  "limit": int(limit)}
        if sig:
            params["sig"] = str(sig)
        reply, _ = self._exchange("manifest_page", **params)
        return reply

    def tombstones(self, share: str, since: float = 0, cursor: int = 0,
                   limit: int = 2000) -> dict:
        """共享端归档索引里的删除记录；旧对端没有该 op，抛 E_OP 由调用方降级。"""
        reply, _ = self.request("tombstones", share=share, since=float(since),
                                cursor=int(cursor), limit=int(limit))
        return {"entries": [e for e in (reply.get("entries") or [])
                            if isinstance(e, dict)],
                "next": int(reply.get("next") or 0)}

    def part(self, share: str, path: str) -> int:
        """返回远端 ``.mozu-part`` 已写入的字节数，没有分片返回 0。"""
        reply, _ = self.request("part", share=share, path=path)
        return int(reply.get("offset") or 0)

    def sync_pause(self) -> bool:
        """本节点是否被对端暂停；旧对端没有该 op，抛 E_OP 由调用方降级。"""
        reply, _ = self.request("sync_pause")
        return bool(reply.get("paused"))

    def stat(self, share: str, path: str) -> dict:
        reply, _ = self.request("stat", share=share, path=path)
        return dict(reply.get("entry") or {})

    def read(self, share: str, path: str, offset: int, size: int) -> tuple[bytes, int, bool]:
        reply, data = self.request("read", share=share, path=path,
                                   offset=int(offset), len=int(size))
        return data, int(reply.get("size") or 0), bool(reply.get("eof"))

    def write(self, share: str, path: str, offset: int, total: int, data: bytes) -> bool:
        reply, _ = self.request("write", body=data, share=share, path=path,
                                offset=int(offset), total=int(total))
        return bool(reply.get("done"))

    def mkdir(self, share: str, path: str) -> None:
        self.request("mkdir", share=share, path=path)

    def move(self, share: str, path: str, to: str) -> None:
        self.request("move", share=share, path=path, to=to)

    def delete(self, share: str, path: str) -> None:
        self.request("delete", share=share, path=path)

    def sha256(self, share: str, path: str) -> str:
        reply, _ = self.request("hash", share=share, path=path)
        return str(reply.get("sha256") or "")
