"""本机 WebDAV 代理：把已认证 mesh 节点的文件共享虚拟成 ``/r/<token>/`` 目录树。

只监听回环地址，按需经 :class:`mozunitor.fileshare.protocol.FileshareClient` 访问对端；
每个 HTTP 请求建一个客户端、用完关闭。令牌错误与越界路径一律 404，不回显真实路径。
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import threading
import time
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit
from xml.sax.saxutils import escape

from .protocol import FileshareError

CHUNK = 1024 * 1024
_ILLEGAL = '\\/:*?"<>|'
_ALLOW = ("OPTIONS, PROPFIND, HEAD, GET, PUT, DELETE, MKCOL, MOVE, "
          "LOCK, UNLOCK, PROPPATCH")
_CODE_STATUS = {"E_NOTFOUND": 404, "E_READONLY": 403, "E_TRAVERSAL": 404,
                "E_LIMIT": 413, "E_CONN": 502}
_RANGE_RE = re.compile(r"^\s*bytes\s*=\s*(\d*)\s*-\s*(\d*)\s*$", re.IGNORECASE)


# ---------------------------------------------------------------- 虚拟树
def _safe_name(name, fallback: str) -> str:
    """把对端路径段净化成可当文件名的形式；不合法/空时用 id 前 6 位。"""
    text = "".join(ch for ch in str(name or "")
                   if ch not in _ILLEGAL and ord(ch) >= 32).strip()
    if text in ("", ".", ".."):
        text = str(fallback or "")[:6]
    return text or "peer"


def _named(rows: list[dict]) -> list[tuple[str, dict]]:
    """把 id/name 行变成（显示名，行）；重名追加 id 前 6 位。"""
    used: set[str] = set()
    out: list[tuple[str, dict]] = []
    for row in rows:
        pid = str(row.get("id") or "")
        base = _safe_name(row.get("name"), pid)
        name = base if base not in used else f"{base} ({pid[:6]})"
        suffix = 2
        while name in used:
            name = f"{base} ({pid[:6]}-{suffix})"
            suffix += 1
        used.add(name)
        out.append((name, row))
    return out


def _dir_entry(href: str, ident: str, now: float) -> dict:
    tag = hashlib.sha1(ident.encode("utf-8")).hexdigest()[:16]
    return {"href": href, "dir": True, "size": 0, "mtime": now, "etag": f'"d-{tag}"'}


def _row_entry(href: str, row: dict, now: float) -> dict:
    is_dir = bool(row.get("dir"))
    mtime_ns = int(row.get("mtime_ns") or 0)
    mtime = mtime_ns / 1e9 if mtime_ns else now
    size = 0 if is_dir else int(row.get("size") or 0)
    return {"href": href, "dir": is_dir, "size": size, "mtime": mtime,
            "etag": f'"{size:x}-{int(mtime * 1000000):x}"'}


def _status_of(exc: FileshareError) -> int:
    return _CODE_STATUS.get(exc.code, 500)


def _peer_ready(peer: dict) -> bool:
    return bool(peer.get("online", True)) and bool(peer.get("fileshare", True))


def _iso(ts: float) -> str:
    return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _multistatus(entries: list[dict]) -> str:
    rows = []
    for entry in entries:
        rows.append(
            "<D:response><D:href>%s</D:href><D:propstat><D:prop>"
            "<D:resourcetype>%s</D:resourcetype>"
            "<D:getcontentlength>%d</D:getcontentlength>"
            "<D:getlastmodified>%s</D:getlastmodified>"
            "<D:getetag>%s</D:getetag>"
            "<D:creationdate>%s</D:creationdate>"
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
            % (escape(entry["href"]), "<D:collection/>" if entry["dir"] else "",
               entry["size"], formatdate(entry["mtime"], usegmt=True),
               escape(entry["etag"]), _iso(entry["mtime"])))
    return ('<?xml version="1.0" encoding="utf-8"?>'
            '<D:multistatus xmlns:D="DAV:">' + "".join(rows) + "</D:multistatus>")


def _parse_range(header: str | None, size: int):
    """解析单段 Range；返回 (start, end)、None（忽略）或 "invalid"。"""
    match = _RANGE_RE.match(header or "")
    if not match:
        return None
    first, last = match.group(1), match.group(2)
    if not first and not last:
        return None
    if not first:
        count = int(last)
        if count <= 0 or size <= 0:
            return "invalid"
        return max(0, size - count), size - 1
    start = int(first)
    end = int(last) if last else size - 1
    if size <= 0 or start >= size or end < start:
        return "invalid"
    return start, min(end, size - 1)


# ---------------------------------------------------------------- HTTP 服务
class _HTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    # Windows 上 SO_REUSEADDR 会允许抢占已被监听的端口，这里必须保持关闭，
    # 端口占用时让 start() 抛 OSError，由调用方顺延选端口。
    allow_reuse_address = False
    dav = None


class WebDAVServer:
    """回环 WebDAV 端点；peer 清单与远端共享列表按 peer_ttl 秒缓存。"""

    def __init__(self, *, token, get_peers, client_factory, bind: str = "127.0.0.1",
                 port: int = 0, state_path=None, peer_ttl: float = 5.0):
        self.token = str(token)
        self.get_peers = get_peers
        self.client_factory = client_factory
        self.bind = bind
        self.state_path = Path(state_path) if state_path else None
        self.peer_ttl = float(peer_ttl)
        self._port = int(port)
        self._readonly = False
        self._lock = threading.Lock()
        self._peers_at = 0.0
        self._peers: list[dict] = []
        self._shares: dict[str, tuple[float, list[dict]]] = {}
        self._httpd: _HTTPServer | None = None
        self._thread: threading.Thread | None = None

    # ------------------------------------------------------------ 生命周期
    def start(self) -> int:
        httpd = _HTTPServer((self.bind, self._port), _Handler)
        httpd.dav = self
        self._port = int(httpd.server_address[1])
        self._httpd = httpd
        self._thread = threading.Thread(target=httpd.serve_forever,
                                        name="fileshare-webdav", daemon=True)
        self._thread.start()
        self._save_state()
        return self._port

    def stop(self) -> None:
        httpd, self._httpd = self._httpd, None
        thread, self._thread = self._thread, None
        if httpd is None:
            return
        httpd.shutdown()
        httpd.server_close()
        if thread is not None:
            thread.join(timeout=5.0)

    @property
    def port(self) -> int:
        return self._port

    @property
    def readonly(self) -> bool:
        return self._readonly

    def set_readonly(self, flag: bool) -> None:
        self._readonly = bool(flag)

    def _save_state(self) -> None:
        """把实际端口落盘给盘符管理用；写不了不影响服务本身。"""
        if self.state_path is None:
            return
        data = {"port": self._port, "token": self.token,
                "readonly": self._readonly, "at": int(time.time())}
        try:
            self.state_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.state_path.with_name(self.state_path.name + ".tmp")
            tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2),
                           encoding="utf-8")
            os.replace(tmp, self.state_path)
        except OSError:
            pass

    # ------------------------------------------------------------ 缓存与查找
    def peers(self) -> list[dict]:
        now = time.monotonic()
        with self._lock:
            if self._peers_at and now - self._peers_at < self.peer_ttl:
                return list(self._peers)
        rows = [p for p in (self.get_peers() or []) if isinstance(p, dict)]
        with self._lock:
            self._peers = rows
            self._peers_at = time.monotonic()
        return list(rows)

    def peer_by_name(self, name: str) -> dict | None:
        for display, peer in _named(self.peers()):
            if display == name:
                return peer
        return None

    def shares(self, peer: dict, client) -> list[dict]:
        key = str(peer.get("id") or "")
        now = time.monotonic()
        with self._lock:
            hit = self._shares.get(key)
            if hit and now - hit[0] < self.peer_ttl:
                return hit[1]
        try:
            rows = client.shares()
        except FileshareError:
            raise
        except Exception as exc:                         # noqa: BLE001 —— 对端不可达
            raise FileshareError("E_CONN", f"读取共享列表失败：{exc}") from exc
        with self._lock:
            self._shares[key] = (time.monotonic(), rows)
        return rows

    def share_by_name(self, peer: dict, client, name: str) -> dict | None:
        for display, row in _named(self.shares(peer, client)):
            if display == name:
                return row
        return None


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "Mozunitor-WebDAV"
    sys_version = ""

    @property
    def dav(self) -> WebDAVServer:
        return self.server.dav

    def log_message(self, *_args) -> None:
        pass

    def handle_one_request(self) -> None:
        """兜底：隧道客户端可能抛出协议外的异常，单请求失败不能拖垮连接层。"""
        try:
            super().handle_one_request()
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception:                                # noqa: BLE001
            self.close_connection = True
            try:
                self._fail(502)
            except Exception:                            # noqa: BLE001
                pass

    # ------------------------------------------------------------ 入口
    def do_OPTIONS(self) -> None:                        # noqa: N802
        if self._route() is None:
            return self._reject()
        self._drain()
        self._respond(200, headers={"DAV": "1, 2", "Allow": _ALLOW,
                                    "Content-Length": "0"})

    def do_PROPFIND(self) -> None:                       # noqa: N802
        self._serve_propfind()

    def do_HEAD(self) -> None:                           # noqa: N802
        self._serve_get(head=True)

    def do_GET(self) -> None:                            # noqa: N802
        self._serve_get(head=False)

    def do_PUT(self) -> None:                            # noqa: N802
        self._serve_put()

    def do_DELETE(self) -> None:                         # noqa: N802
        self._serve_delete()

    def do_MKCOL(self) -> None:                          # noqa: N802
        self._serve_mkcol()

    def do_MOVE(self) -> None:                           # noqa: N802
        self._serve_move()

    def do_LOCK(self) -> None:                           # noqa: N802
        if self._route() is None:
            return self._reject()
        self._drain()
        token = f"opaquelocktoken:{uuid.uuid4()}"
        href = escape(urlsplit(self.path).path)
        body = ('<?xml version="1.0" encoding="utf-8"?>'
                '<D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock>'
                '<D:locktype><D:write/></D:locktype>'
                '<D:lockscope><D:exclusive/></D:lockscope>'
                '<D:depth>infinity</D:depth>'
                '<D:owner>Mozunitor</D:owner>'
                '<D:timeout>Second-3600</D:timeout>'
                f'<D:locktoken><D:href>{token}</D:href></D:locktoken>'
                f'<D:lockroot><D:href>{href}</D:href></D:lockroot>'
                '</D:activelock></D:lockdiscovery></D:prop>')
        self._respond(200, body=body.encode("utf-8"),
                      content_type='application/xml; charset="utf-8"',
                      headers={"Lock-Token": f"<{token}>"})

    def do_UNLOCK(self) -> None:                         # noqa: N802
        if self._route() is None:
            return self._reject()
        self._drain()
        self._respond(204)

    def do_PROPPATCH(self) -> None:                      # noqa: N802
        if self._route() is None:
            return self._reject()
        self._drain()
        self._xml(207, '<D:multistatus xmlns:D="DAV:"/>')

    # ------------------------------------------------------------ 响应
    def _respond(self, status: int, *, headers: dict | None = None,
                 body: bytes = b"", content_type: str | None = None) -> None:
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        if status != 204 and not any(key.lower() == "content-length"
                                     for key in (headers or {})):
            self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def _xml(self, status: int, text: str) -> None:
        self._respond(status, body=text.encode("utf-8"),
                      content_type='application/xml; charset="utf-8"')

    def _fail(self, status: int, text: str = "") -> None:
        body = text.encode("utf-8") if text else b""
        self._respond(status, body=body,
                      content_type="text/plain; charset=utf-8" if text else None)

    def _reject(self) -> None:
        """未知路径或错误令牌：404 且断开连接（可能还有未读请求体）。"""
        self.close_connection = True
        self._fail(404)

    # ------------------------------------------------------------ 路径与请求体
    @staticmethod
    def _decode_path(path: str):
        trailing = path.endswith("/")
        parts = path.split("/")
        if not parts or parts[0] != "":
            return None
        parts = parts[1:]
        if trailing and parts:
            parts = parts[:-1]
        segs: list[str] = []
        for part in parts:
            if not part:
                return None
            try:
                seg = unquote(part, errors="strict")
            except (UnicodeDecodeError, ValueError):
                return None
            if seg in (".", "..") or "/" in seg or "\\" in seg or "\x00" in seg:
                return None
            segs.append(seg)
        return segs, trailing

    def _route(self):
        decoded = self._decode_path(urlsplit(self.path).path)
        if decoded is None:
            return None
        segs, trailing = decoded
        if len(segs) < 2 or segs[0] != "r" or segs[1] != self.dav.token:
            return None
        return segs[2:], trailing

    def _content_length(self) -> int | None:
        raw = self.headers.get("Content-Length")
        if raw is None:
            return None
        try:
            value = int(raw)
        except (TypeError, ValueError):
            return None
        return value if value >= 0 else None

    def _read_chunked(self) -> bytes:
        chunks: list[bytes] = []
        while True:
            line = self.rfile.readline(1024)
            if not line:
                raise FileshareError("E_CONN", "请求体提前结束")
            try:
                size = int(line.split(b";", 1)[0].strip() or b"0", 16)
            except ValueError as exc:
                raise FileshareError("E_CONN", "chunked 请求体不合法") from exc
            if size == 0:
                while True:
                    trailer = self.rfile.readline(1024)
                    if trailer in (b"\r\n", b"\n", b""):
                        return b"".join(chunks)
            data = self.rfile.read(size)
            if len(data) != size:
                raise FileshareError("E_CONN", "请求体提前结束")
            chunks.append(data)
            self.rfile.read(2)

    def _drain(self) -> None:
        try:
            if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
                self._read_chunked()
                return
            left = self._content_length()
            while left and left > 0:
                block = self.rfile.read(min(CHUNK, left))
                if not block:
                    break
                left -= len(block)
        except (OSError, FileshareError):
            self.close_connection = True

    @contextmanager
    def _client(self, peer: dict):
        try:
            client = self.dav.client_factory(peer)
        except Exception as exc:                         # noqa: BLE001 —— 对端不可达
            raise FileshareError("E_CONN", f"连接设备失败：{exc}") from exc
        try:
            yield client
        finally:
            client.close()

    # ------------------------------------------------------------ PROPFIND
    def _serve_propfind(self) -> None:
        route = self._route()
        if route is None:
            return self._reject()
        segs, _trailing = route
        self._drain()
        depth = 1 if (self.headers.get("Depth") or "0").strip().lower() in (
            "1", "infinity") else 0
        try:
            entries = self._root_entries(depth) if not segs else self._tree_entries(segs, depth)
        except FileshareError as exc:
            return self._fail(_status_of(exc))
        except OSError:
            return self._fail(502)
        if entries is None:
            return self._fail(404)
        self._xml(207, _multistatus(entries))

    def _root_entries(self, depth: int) -> list[dict]:
        now = time.time()
        base = f"/r/{quote(self.dav.token, safe='')}/"
        entries = [_dir_entry(base, "root", now)]
        if depth:
            for name, peer in _named(self.dav.peers()):
                entries.append(_dir_entry(base + quote(name, safe="") + "/",
                                          f"peer:{peer.get('id')}", now))
        return entries

    def _tree_entries(self, segs: list[str], depth: int) -> list[dict] | None:
        peer = self.dav.peer_by_name(segs[0])
        if peer is None:
            return None
        if not _peer_ready(peer):
            raise FileshareError("E_CONN", "设备不可达")
        now = time.time()
        base = f"/r/{quote(self.dav.token, safe='')}/"
        peer_href = base + quote(segs[0], safe="") + "/"
        if len(segs) == 1:
            entries = [_dir_entry(peer_href, f"peer:{peer.get('id')}", now)]
            if not depth:
                return entries
            with self._client(peer) as client:
                for name, row in _named(self.dav.shares(peer, client)):
                    ident = f"share:{row.get('id')}"
                    entries.append(_dir_entry(peer_href + quote(name, safe="") + "/",
                                              ident, now))
            return entries
        with self._client(peer) as client:
            share = self.dav.share_by_name(peer, client, segs[1])
            if share is None:
                return None
            sid = str(share.get("id") or "")
            rel = "/".join(segs[2:])
            share_href = peer_href + quote(segs[1], safe="") + "/"
            if not rel:
                entries = [_dir_entry(share_href, f"share:{sid}", now)]
                if depth:
                    for row in client.list_dir(sid, ""):
                        href = share_href + quote(str(row.get("name") or ""), safe="")
                        entries.append(_row_entry(href + ("/" if row.get("dir") else ""),
                                                  row, now))
                return entries
            row = client.stat(sid, rel)
            href = share_href + "/".join(quote(part, safe="") for part in segs[2:])
            if row.get("dir"):
                href += "/"
            entries = [_row_entry(href, row, now)]
            if depth and row.get("dir"):
                for child in client.list_dir(sid, rel):
                    tail = quote(str(child.get("name") or ""), safe="")
                    if child.get("dir"):
                        tail += "/"
                    entries.append(_row_entry(href + tail, child, now))
            return entries

    # ------------------------------------------------------------ GET/HEAD
    def _serve_get(self, head: bool) -> None:
        route = self._route()
        if route is None:
            return self._reject()
        segs, _trailing = route
        if len(segs) < 3:
            return self._fail(404)
        peer = self.dav.peer_by_name(segs[0])
        if peer is None:
            return self._fail(404)
        if not _peer_ready(peer):
            return self._fail(502)
        try:
            with self._client(peer) as client:
                share = self.dav.share_by_name(peer, client, segs[1])
                if share is None:
                    return self._fail(404)
                sid = str(share.get("id") or "")
                rel = "/".join(segs[2:])
                entry = client.stat(sid, rel)
                if entry.get("dir"):
                    return self._fail(404)
                size = int(entry.get("size") or 0)
                parsed = _parse_range(self.headers.get("Range"), size)
                if parsed == "invalid":
                    return self._respond(416, headers={
                        "Content-Range": f"bytes */{size}", "Content-Length": "0"})
                start, end = parsed if parsed else (0, size - 1)
                length = max(0, end - start + 1) if size else 0
                if not length:
                    start = 0
                self.send_response(206 if parsed else 200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(length))
                if parsed:
                    self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
                self.end_headers()
                if head or length == 0:
                    return
                offset, left = start, length
                while left > 0:
                    data, _total, _eof = client.read(sid, rel, offset,
                                                     min(left, CHUNK))
                    if not data:
                        self.close_connection = True
                        return
                    self.wfile.write(data)
                    offset += len(data)
                    left -= len(data)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except FileshareError as exc:
            return self._fail(_status_of(exc))
        except OSError:
            return self._fail(502)

    # ------------------------------------------------------------ PUT
    def _serve_put(self) -> None:
        route = self._route()
        if route is None:
            return self._reject()
        segs, _trailing = route
        if len(segs) < 3:
            self._drain()
            return self._fail(405)
        peer = self.dav.peer_by_name(segs[0])
        if peer is None:
            self._drain()
            return self._fail(404)
        if not _peer_ready(peer):
            self._drain()
            return self._fail(502)
        if self.dav.readonly:
            self._drain()
            return self._fail(403)
        chunked = "chunked" in (self.headers.get("Transfer-Encoding") or "").lower()
        if not chunked and self._content_length() is None:
            self.close_connection = True
            return self._fail(411)
        try:
            with self._client(peer) as client:
                share = self.dav.share_by_name(peer, client, segs[1])
                if share is None:
                    self._drain()
                    return self._fail(404)
                if share.get("access") != "write":
                    self._drain()
                    return self._fail(403)
                sid = str(share.get("id") or "")
                rel = "/".join(segs[2:])
                parent = rel.rsplit("/", 1)[0] if "/" in rel else ""
                if parent and not client.stat(sid, parent).get("dir"):
                    self._drain()
                    return self._fail(409)
                exists = True
                try:
                    client.stat(sid, rel)
                except FileshareError as exc:
                    if exc.code != "E_NOTFOUND":
                        raise
                    exists = False
                self._write_body(client, sid, rel, chunked)
                if exists:
                    self._respond(204)
                else:
                    self._respond(201, headers={"Content-Length": "0"})
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except FileshareError as exc:
            self.close_connection = True
            return self._fail(_status_of(exc))
        except OSError:
            self.close_connection = True
            return self._fail(502)

    def _write_body(self, client, sid: str, rel: str, chunked: bool) -> None:
        if chunked:
            data = self._read_chunked()
            total = len(data)
            if total == 0:
                client.write(sid, rel, 0, 0, b"")
                return
            offset = 0
            while offset < total:
                block = data[offset:offset + CHUNK]
                client.write(sid, rel, offset, total, block)
                offset += len(block)
            return
        total = self._content_length() or 0
        if total == 0:
            client.write(sid, rel, 0, 0, b"")
            return
        offset = 0
        while offset < total:
            block = self.rfile.read(min(CHUNK, total - offset))
            if not block:
                raise FileshareError("E_CONN", "请求体不完整")
            client.write(sid, rel, offset, total, block)
            offset += len(block)

    # ------------------------------------------------------------ DELETE/MKCOL/MOVE
    def _serve_delete(self) -> None:
        route = self._route()
        if route is None:
            return self._reject()
        segs, _trailing = route
        self._drain()
        if len(segs) < 3:
            return self._fail(403)
        peer = self.dav.peer_by_name(segs[0])
        if peer is None:
            return self._fail(404)
        if not _peer_ready(peer):
            return self._fail(502)
        if self.dav.readonly:
            return self._fail(403)
        try:
            with self._client(peer) as client:
                share = self.dav.share_by_name(peer, client, segs[1])
                if share is None:
                    return self._fail(404)
                if share.get("access") != "write":
                    return self._fail(403)
                client.delete(str(share.get("id") or ""), "/".join(segs[2:]))
                self._respond(204, headers={"Content-Length": "0"})
        except FileshareError as exc:
            return self._fail(_status_of(exc))
        except OSError:
            return self._fail(502)

    def _serve_mkcol(self) -> None:
        route = self._route()
        if route is None:
            return self._reject()
        segs, _trailing = route
        self._drain()
        if len(segs) < 3:
            return self._fail(403)
        peer = self.dav.peer_by_name(segs[0])
        if peer is None:
            return self._fail(404)
        if not _peer_ready(peer):
            return self._fail(502)
        if self.dav.readonly:
            return self._fail(403)
        try:
            with self._client(peer) as client:
                share = self.dav.share_by_name(peer, client, segs[1])
                if share is None:
                    return self._fail(404)
                if share.get("access") != "write":
                    return self._fail(403)
                sid = str(share.get("id") or "")
                rel = "/".join(segs[2:])
                parent = rel.rsplit("/", 1)[0] if "/" in rel else ""
                if parent and not client.stat(sid, parent).get("dir"):
                    return self._fail(409)
                try:
                    client.stat(sid, rel)
                except FileshareError as exc:
                    if exc.code != "E_NOTFOUND":
                        raise
                else:
                    return self._fail(405)
                client.mkdir(sid, rel)
                self._respond(201, headers={"Content-Length": "0"})
        except FileshareError as exc:
            return self._fail(_status_of(exc))
        except OSError:
            return self._fail(502)

    def _destination(self):
        raw = self.headers.get("Destination")
        if not raw:
            return None
        parts = urlsplit(raw)
        host = self.headers.get("Host") or ""
        if parts.netloc and host and parts.netloc.lower() != host.lower():
            return "cross"
        decoded = self._decode_path(parts.path)
        if decoded is None:
            return "cross"
        segs, trailing = decoded
        if len(segs) < 2 or segs[0] != "r" or segs[1] != self.dav.token:
            return "cross"
        return segs[2:], trailing

    def _serve_move(self) -> None:
        route = self._route()
        if route is None:
            return self._reject()
        segs, _trailing = route
        self._drain()
        if len(segs) < 3:
            return self._fail(403)
        peer = self.dav.peer_by_name(segs[0])
        if peer is None:
            return self._fail(404)
        if not _peer_ready(peer):
            return self._fail(502)
        if self.dav.readonly:
            return self._fail(403)
        dest = self._destination()
        if dest is None:
            return self._fail(400)
        if dest == "cross":
            return self._fail(502)
        dsegs = dest[0]
        if len(dsegs) < 3:
            return self._fail(502)
        target_peer = self.dav.peer_by_name(dsegs[0])
        if target_peer is None or str(target_peer.get("id")) != str(peer.get("id")):
            return self._fail(502)
        try:
            with self._client(peer) as client:
                share = self.dav.share_by_name(peer, client, segs[1])
                if share is None:
                    return self._fail(404)
                if share.get("access") != "write":
                    return self._fail(403)
                dst_share = self.dav.share_by_name(peer, client, dsegs[1])
                if dst_share is None:
                    return self._fail(404)
                sid = str(share.get("id") or "")
                if str(dst_share.get("id") or "") != sid:
                    return self._fail(502)
                to_rel = "/".join(dsegs[2:])
                parent = to_rel.rsplit("/", 1)[0] if "/" in to_rel else ""
                if parent and not client.stat(sid, parent).get("dir"):
                    return self._fail(409)
                client.move(sid, "/".join(segs[2:]), to_rel)
                self._respond(201, headers={"Content-Length": "0"})
        except FileshareError as exc:
            return self._fail(_status_of(exc))
        except OSError:
            return self._fail(502)
