"""隧道文件协议 ``mozf1``：共享端在 mesh 隧道上直接提供目录与文件访问。

帧格式：一行 UTF-8 JSON 头 + ``\\n``，可选的二进制体长度由头部的 ``body`` 声明。
服务端只信任调用方给出的共享 id 与相对路径，一切路径解析交 :class:`ShareStore`。
"""
from __future__ import annotations

import hashlib
import json
import os
import socket

from .shares import ShareError, ShareStore

PROTO = 1
MAX_HEADER = 65536
MAX_CHUNK = 1024 * 1024
MAX_LIST = 5000
WRITE_OPS = {"write", "mkdir", "move", "delete"}
PART_SUFFIX = ".mozu-part"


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


# ---------------------------------------------------------------- 服务端
def _dispatch(req: dict, store: ShareStore, peer_id: str, node: dict,
              archive=None) -> tuple[dict, bytes]:
    op = str(req.get("op") or "")
    if op == "hello":
        return {"ok": True, "proto": PROTO, "fileshare": 1, "node": node}, b""
    if op == "shares":
        return {"ok": True, "shares": store.public_list()}, b""
    if op not in ("list", "stat", "read", "write", "mkdir", "move", "delete", "hash",
                  "manifest", "part"):
        raise FileshareError("E_OP", f"未知操作：{op}")

    share, target = store.resolve(str(req.get("share") or ""), str(req.get("path") or ""))
    rel = str(req.get("path") or "")
    readonly = share["access"] != "write"
    if readonly and op in WRITE_OPS:
        raise FileshareError("E_READONLY", "该共享是只读的")

    if op == "part":
        part_path = target + PART_SUFFIX
        offset = os.path.getsize(part_path) if os.path.isfile(part_path) else 0
        return {"ok": True, "offset": int(offset)}, b""

    if op == "manifest":
        if not os.path.isdir(target):
            raise FileshareError("E_NOTFOUND", "目录不存在")
        limit = int(req.get("limit") or 20000)
        if not (1 <= limit <= 50000):
            raise FileshareError("E_LIMIT", "清单条数超限")
        rows: list[dict] = []
        truncated = False
        for root, dirs, files in os.walk(target):
            dirs[:] = [d for d in dirs if not os.path.islink(os.path.join(root, d))]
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
            os.replace(part, target)
        return {"ok": True, "offset": offset + len(body), "done": done}, b""

    if op == "mkdir":
        os.makedirs(target, exist_ok=True)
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
        os.replace(target, dst)
        return {"ok": True}, b""

    if op == "delete":
        if os.path.exists(target):
            _archive_safe(archive, share, rel)
        if os.path.isdir(target):
            os.rmdir(target)
        else:
            os.remove(target)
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
                     node: dict, audit=None, archive=None,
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
                reply, body = _dispatch(req, store, peer_id, node, archive)
            except ShareError as exc:
                reply, body = _err("E_TRAVERSAL", str(exc)), b""
            except FileshareError as exc:
                reply, body = _err(exc.code, exc.message), b""
            except FileNotFoundError:
                reply, body = _err("E_NOTFOUND", "路径不存在"), b""
            except PermissionError:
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


def _archive_safe(callback, share: dict, rel: str) -> None:
    """覆盖/删除前通知共享级归档；归档失败不能影响协议主流程。"""
    if callback is None:
        return
    try:
        callback(share, str(rel))
    except Exception:                              # noqa: BLE001 —— 归档尽力而为
        pass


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

    def request(self, op: str, *, body: bytes = b"", **params) -> tuple[dict, bytes]:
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
                if not reply.get("ok"):
                    raise FileshareError(str(reply.get("code") or "E_IO"),
                                         str(reply.get("error") or "请求失败"))
                return reply, data
            except FileshareError:
                raise
            except (OSError, ValueError) as exc:
                last = exc
                self.close()
                if attempt == 1:
                    break
        raise FileshareError("E_CONN", f"隧道不可用：{last}")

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

    def part(self, share: str, path: str) -> int:
        """返回远端 ``.mozu-part`` 已写入的字节数，没有分片返回 0。"""
        reply, _ = self.request("part", share=share, path=path)
        return int(reply.get("offset") or 0)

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
