#!/usr/bin/env python3
"""文件共享 WebDAV 代理自测：假 peer + 回环代理，不碰真实盘符与真实 ``.state``。

用法::

    python tools/fileshare_webdav_selftest.py

每条用例走 ``http.client``，覆盖错误令牌 404、PROPFIND 三级虚拟树、GET/Range/HEAD、
PUT（Content-Length 与 chunked）、MKCOL、MOVE、DELETE、LOCK/UNLOCK、只读 403、
离线 502、中文文件名往返与 ``mount`` 纯函数；全 PASS 返回 0。
"""
from __future__ import annotations

import http.client
import socket
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import quote

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except (AttributeError, OSError, ValueError):
    pass

from mozunitor.fileshare import mount
from mozunitor.fileshare.protocol import FileshareClient, serve_connection
from mozunitor.fileshare.shares import ShareStore
from mozunitor.fileshare.webdav import WebDAVServer

TOKEN = "t0ken"
NS = {"D": "DAV:"}
PROPFIND_BODY = (
    '<?xml version="1.0" encoding="utf-8"?>'
    '<D:propfind xmlns:D="DAV:"><D:prop>'
    "<D:resourcetype/><D:getcontentlength/><D:getlastmodified/>"
    "<D:getetag/><D:creationdate/></D:prop></D:propfind>")
CHECKS: list[str] = []
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    (CHECKS if cond else FAILS).append(name)
    return bool(cond)


class FakePeer:
    """一条 TCP 监听 + ShareStore，模拟 mesh 隧道另一端的文件共享节点。"""

    def __init__(self, store: ShareStore, node: dict):
        self.store = store
        self.node = node
        self.peer_id = str(node.get("id") or "")
        self._stop = False
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(16)
        self.sock.settimeout(0.2)
        self.port = int(self.sock.getsockname()[1])
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop:
            try:
                conn, _addr = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn) -> None:
        try:
            serve_connection(conn, store=self.store, peer_id=self.peer_id,
                             node=self.node, timeout=10.0)
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def stop(self) -> None:
        self._stop = True
        try:
            self.sock.close()
        except OSError:
            pass


def request(conn, method: str, path: str, *, body=None, headers=None):
    conn.request(method, path, body=body, headers=dict(headers or {}))
    resp = conn.getresponse()
    return resp.status, resp, resp.read()


def propfind(conn, path: str, depth: str = "1"):
    status, _resp, data = request(
        conn, "PROPFIND", path, body=PROPFIND_BODY.encode("utf-8"),
        headers={"Depth": depth,
                 "Content-Type": 'application/xml; charset="utf-8"'})
    hrefs: list[str] = []
    props: list[set[str]] = []
    if status == 207:
        root = ET.fromstring(data)
        for node in root.findall("D:response", NS):
            hrefs.append(node.findtext("D:href", default="", namespaces=NS))
            props.append({child.tag.rsplit("}", 1)[-1]
                          for child in node.findall("D:propstat/D:prop/*", NS)})
    return status, hrefs, props


def url(*parts, directory: bool = False) -> str:
    base = f"/r/{TOKEN}/"
    if not parts:
        return base
    text = base + "/".join(quote(str(part), safe="") for part in parts)
    return text + "/" if directory else text


def main() -> int:
    print("=== fileshare webdav selftest ===")
    tmp = Path(tempfile.mkdtemp(prefix="mozu-dav-"))
    share_root = tmp / "share"
    nested = share_root / "子目录"
    nested.mkdir(parents=True)
    payload = b"0123456789" * 10
    (share_root / "hello.bin").write_bytes(payload)
    (nested / "笔记.txt").write_text("嵌套中文内容", encoding="utf-8")
    (share_root / "中文文件.txt").write_text("中文正文", encoding="utf-8")
    ro_root = tmp / "readonly"
    ro_root.mkdir()
    (ro_root / "只读.txt").write_text("只读", encoding="utf-8")
    store = ShareStore(tmp / "shares.json")
    store.add("文档", str(share_root), "write")
    store.add("只读", str(ro_root), "read")
    peer = FakePeer(store, {"id": "p1", "name": "假节点"})
    peer.start()

    def get_peers() -> list[dict]:
        return [{"id": "p1", "name": "假节点", "online": True,
                 "fileshare": True, "port": peer.port}]

    def client_factory(row: dict) -> FileshareClient:
        return FileshareClient(row, lambda item: socket.create_connection(
            ("127.0.0.1", int(item["port"])), timeout=5.0))

    dav = WebDAVServer(token=TOKEN, get_peers=get_peers,
                       client_factory=client_factory, port=0,
                       state_path=tmp / "webdav.json", peer_ttl=0.0)
    port = dav.start()
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    try:
        _http_checks(conn, port, dav, share_root, peer)
    except Exception as exc:                             # noqa: BLE001
        check("网络用例未抛异常", False, f"{type(exc).__name__}: {exc}")
    finally:
        peer.stop()
        dav.stop()
        conn.close()
    _factory_error_check(get_peers)
    _mount_checks(tmp)
    print(f"\n{len(CHECKS)} PASS / {len(FAILS)} FAIL")
    if FAILS:
        print("失败项：" + "；".join(FAILS))
    print(f"临时目录：{tmp}")
    return 0 if not FAILS else 1


def _http_checks(conn, port: int, dav: WebDAVServer, share_root: Path, peer) -> None:
    def fresh(method: str, path: str) -> tuple[int, bytes]:
        other = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
        try:
            status, _resp, data = request(other, method, path)
            return status, data
        finally:
            other.close()

    # 1 令牌与路径前缀
    statuses = [fresh("GET", "/r/nope/x")[0],
                fresh("PROPFIND", "/r/nope/x")[0],
                fresh("GET", "/")[0]]
    bad_body = fresh("GET", "/r/nope/x")[1]
    check("错误令牌/未知路径 404", statuses == [404, 404, 404] and bad_body == b"",
          str(statuses))

    # OPTIONS
    status, resp, _data = request(conn, "OPTIONS", url(directory=True))
    check("OPTIONS 声明 DAV 1,2 与方法集",
          status == 200 and "1, 2" in (resp.getheader("DAV") or "")
          and "PROPFIND" in (resp.getheader("Allow") or "")
          and "PUT" in (resp.getheader("Allow") or ""), str(status))

    # 2 根列出设备
    known = {"resourcetype", "getcontentlength", "getlastmodified",
             "getetag", "creationdate"}
    status, hrefs, props = propfind(conn, url(directory=True))
    peer_href = url("假节点", directory=True)
    check("PROPFIND 根列出设备", status == 207 and peer_href in hrefs,
          f"status={status} hrefs={len(hrefs)}")
    check("PROPFIND 属性齐全", bool(props) and known <= props[0],
          str(sorted(props[0]) if props else []))

    # 3 设备列出共享
    doc_href = url("假节点", "文档", directory=True)
    ro_href = url("假节点", "只读", directory=True)
    status, hrefs, _props = propfind(conn, peer_href)
    check("PROPFIND 设备列出共享",
          status == 207 and doc_href in hrefs and ro_href in hrefs,
          str(hrefs)[:200])

    # 4 共享内目录
    status, hrefs, _props = propfind(conn, url("假节点", "文档", "子目录",
                                               directory=True))
    note_href = url("假节点", "文档", "子目录", "笔记.txt")
    check("PROPFIND 共享内目录", status == 207 and note_href in hrefs,
          str(hrefs)[:200])

    # 5 GET 全文
    status, resp, data = request(conn, "GET", url("假节点", "文档", "hello.bin"))
    check("GET 全文", status == 200 and data == payload_of(share_root)
          and resp.getheader("Content-Length") == str(len(payload_of(share_root))),
          f"status={status} len={len(data)}")

    # 6 Range 206
    status, resp, data = request(conn, "GET", url("假节点", "文档", "hello.bin"),
                                 headers={"Range": "bytes=10-19"})
    size = len(payload_of(share_root))
    check("GET Range 206", status == 206 and data == payload_of(share_root)[10:20]
          and resp.getheader("Content-Range") == f"bytes 10-19/{size}",
          f"status={status} range={resp.getheader('Content-Range')}")

    # HEAD
    status, resp, data = request(conn, "HEAD", url("假节点", "文档", "hello.bin"))
    check("HEAD 只回头部", status == 200 and data == b""
          and resp.getheader("Content-Length") == str(size), f"status={status}")

    # 7 PUT 新文件（2.5 MiB，走多块写）
    upload = bytes(range(256)) * (10 * 1024 + 1)
    status, _resp, _data = request(conn, "PUT", url("假节点", "文档", "上传.bin"),
                                   body=upload,
                                   headers={"Content-Type": "application/octet-stream"})
    check("PUT 分块写入", status == 201
          and (share_root / "上传.bin").read_bytes() == upload, f"status={status}")

    # chunked PUT
    chunked_path = url("假节点", "文档", "chunked.txt")
    conn.putrequest("PUT", chunked_path)
    conn.putheader("Transfer-Encoding", "chunked")
    conn.putheader("Content-Type", "application/octet-stream")
    conn.endheaders()
    for piece in (b"chunked-", "中文".encode("utf-8")):
        conn.send(f"{len(piece):x}\r\n".encode("ascii") + piece + b"\r\n")
    conn.send(b"0\r\n\r\n")
    resp = conn.getresponse()
    status = resp.status
    resp.read()
    check("PUT chunked 请求体", status == 201
          and (share_root / "chunked.txt").read_bytes() == "chunked-中文".encode("utf-8"),
          f"status={status}")

    empty_path = share_root / "空文件.txt"
    status, _resp, _data = request(conn, "PUT", url("假节点", "文档", "空文件.txt"),
                                   body=b"",
                                   headers={"Content-Type": "application/octet-stream"})
    check("PUT 空文件", status == 201 and empty_path.is_file()
          and empty_path.stat().st_size == 0
          and not (share_root / "空文件.txt.mozu-part").exists(),
          f"status={status}")

    # 8 MKCOL
    status, _resp, _data = request(conn, "MKCOL", url("假节点", "文档", "新建目录"))
    check("MKCOL 建目录", status == 201 and (share_root / "新建目录").is_dir(),
          f"status={status}")

    # 9 MOVE 改名
    origin = f"http://127.0.0.1:{port}"
    src = url("假节点", "文档", "上传.bin")
    dst = url("假节点", "文档", "改名.bin")
    status, _resp, _data = request(conn, "MOVE", src,
                                   headers={"Destination": origin + dst})
    check("MOVE 改名", status == 201
          and not (share_root / "上传.bin").exists()
          and (share_root / "改名.bin").read_bytes() == upload, f"status={status}")

    # 10 DELETE
    status, _resp, _data = request(conn, "DELETE", dst)
    check("DELETE 删除", status == 204 and not (share_root / "改名.bin").exists(),
          f"status={status}")

    # LOCK/UNLOCK
    lock_path = url("假节点", "文档", "hello.bin")
    status, resp, data = request(conn, "LOCK", lock_path, body=b"")
    lock_token = resp.getheader("Lock-Token") or ""
    check("LOCK 返回假锁与 lockdiscovery",
          status == 200 and lock_token.startswith("<opaquelocktoken:")
          and b"lockdiscovery" in data, f"status={status} token={lock_token[:24]}")
    status, _resp, _data = request(conn, "UNLOCK", lock_path,
                                   headers={"Lock-Token": lock_token})
    check("UNLOCK 204", status == 204, f"status={status}")

    # PROPPATCH 空 207
    status, _resp, _data = request(conn, "PROPPATCH", lock_path,
                                   body=PROPFIND_BODY.encode("utf-8"),
                                   headers={"Content-Type":
                                            'application/xml; charset="utf-8"'})
    check("PROPPATCH 207 空响应", status == 207, f"status={status}")

    # 11 只读共享写 403
    status, _resp, _data = request(conn, "PUT", url("假节点", "只读", "新.txt"),
                                   body=b"x",
                                   headers={"Content-Type": "application/octet-stream"})
    check("只读共享 PUT 403", status == 403, f"status={status}")
    status, _resp, data = request(conn, "GET", url("假节点", "文档", "hello.bin"))
    check("403 后连接可复用", status == 200 and data == payload_of(share_root),
          f"status={status}")

    # 12 全局只读
    dav.set_readonly(True)
    try:
        statuses = [
            request(conn, "PUT", url("假节点", "文档", "只读.txt"), body=b"y",
                    headers={"Content-Type": "application/octet-stream"})[0],
            request(conn, "DELETE", url("假节点", "文档", "hello.bin"))[0],
            request(conn, "MKCOL", url("假节点", "文档", "只读目录"))[0],
            request(conn, "MOVE", url("假节点", "文档", "hello.bin"),
                    headers={"Destination": origin + url("假节点", "文档", "x.bin")})[0],
        ]
    finally:
        dav.set_readonly(False)
    check("全局只读写方法 403", statuses == [403, 403, 403, 403], str(statuses))
    restored = url("假节点", "文档", "恢复.txt")
    status, _resp, _data = request(conn, "PUT", restored, body=b"ok",
                                   headers={"Content-Type": "text/plain"})
    check("取消只读后可写", status in (201, 204), f"status={status}")
    request(conn, "DELETE", restored)

    # 13 中文文件名往返
    status, hrefs, _props = propfind(conn, url("假节点", "文档", directory=True))
    cn_href = url("假节点", "文档", "中文文件.txt")
    check("中文文件名列出且 href 编码", status == 207 and cn_href in hrefs,
          f"status={status} href={cn_href}")
    status, _resp, data = request(conn, "GET", cn_href)
    check("中文文件名往返读取", status == 200
          and data.decode("utf-8") == "中文正文", f"status={status}")
    new_cn = url("假节点", "文档", "新中文.txt")
    status, _resp, _data = request(conn, "PUT", new_cn,
                                   body="新中文内容".encode("utf-8"),
                                   headers={"Content-Type": "text/plain; charset=utf-8"})
    check("中文文件名上传", status == 201
          and (share_root / "新中文.txt").read_text(encoding="utf-8") == "新中文内容",
          f"status={status}")

    # 14 离线 502（关闭假 peer）
    peer_href = url("假节点", directory=True)
    peer.stop()
    time.sleep(0.2)
    status, _hrefs, _props = propfind(conn, peer_href)
    check("peer 离线 PROPFIND 502", status == 502, f"status={status}")


def payload_of(share_root: Path) -> bytes:
    return (share_root / "hello.bin").read_bytes()


def _factory_error_check(get_peers) -> None:
    """client_factory 抛协议外异常（如认证失败）时应回 502 而不是断连接。"""
    def broken(_peer):
        raise RuntimeError("模拟认证失败")

    server = WebDAVServer(token=TOKEN, get_peers=get_peers,
                          client_factory=broken, port=0)
    port = server.start()
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    try:
        status, _resp, _data = request(
            conn, "PROPFIND", url("假节点", directory=True),
            body=PROPFIND_BODY.encode("utf-8"), headers={"Depth": "1"})
    finally:
        conn.close()
        server.stop()
    check("client_factory 异常映射 502", status == 502, f"status={status}")


def _mount_checks(tmp: Path) -> None:
    expected = "\\\\127.0.0.1@38101\\DavWWWRoot\\r\\t0ken"
    check("mapping_url 形状", mount.mapping_url("Z", 38101, "t0ken") == expected,
          mount.mapping_url("Z", 38101, "t0ken"))
    check("mapping_url 容忍小写与冒号",
          mount.mapping_url("z:", 38101, "t0ken") == expected)
    cn_text = ("\n新连接记录\n\n"
               "    状态       本地        远程                      网络\n\n"
               "---------------------------------------------------------------\n"
               "OK           Z:        \\\\127.0.0.1@38101\\DavWWWRoot\\r\\t0ken"
               "     Microsoft Windows Network\n"
               "断开         Y:        \\\\10.0.0.2@9000\\DavWWWRoot\\r\\abc"
               "     Microsoft Windows Network\n"
               "命令成功完成。\n")
    cn_expected = {"Z": "\\\\127.0.0.1@38101\\DavWWWRoot\\r\\t0ken",
                   "Y": "\\\\10.0.0.2@9000\\DavWWWRoot\\r\\abc"}
    check("parse_net_use 中文表头", mount.parse_net_use(cn_text) == cn_expected,
          str(mount.parse_net_use(cn_text)))
    en_text = ("New connections will be remembered.\n\n"
               "Status       Local     Remote                    Network\n\n"
               "-------------------------------------------------------------------------------\n"
               "OK           Z:        \\\\127.0.0.1@38101\\DavWWWRoot\\r\\t0ken"
               "     Microsoft Windows Network\n"
               "The command completed successfully.\n")
    check("parse_net_use 英文表头",
          mount.parse_net_use(en_text) == {"Z": cn_expected["Z"]},
          str(mount.parse_net_use(en_text)))
    check("parse_net_use 容忍缺省状态列",
          mount.parse_net_use("             W:        \\\\127.0.0.1@1\\DavWWWRoot\\r\\t\n")
          == {"W": "\\\\127.0.0.1@1\\DavWWWRoot\\r\\t"})
    check("parse_net_use 忽略表头行",
          mount.parse_net_use("Status       Local     Remote     Network\n")
          == {})
    mount_path = tmp / "mount.json"
    info = {"letter": "Z", "port": 38101, "token": "t0ken",
            "readonly": False, "at": 1730000000}
    mount.save_mount(mount_path, info)
    check("save/load_mount 往返", mount.load_mount(mount_path) == info,
          str(mount.load_mount(mount_path)))
    mount.clear_mount(mount_path)
    check("clear_mount 清除状态", mount.load_mount(mount_path) is None)


if __name__ == "__main__":
    raise SystemExit(main())
