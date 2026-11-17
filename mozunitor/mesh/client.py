"""1.2 mesh 客户端：挑战应答、服务目录与绕过 HTTP 库的隧道连接。

只做「本机作为发起方」这一侧：证明自己知道与对端相同的用户名/口令、拉目录、
建立字节流。服务端逻辑在 `monitor_server.Handler` 与 `mozunitor/security/mesh.py`。
"""
from __future__ import annotations

import hashlib
import hmac
import json
import socket
import ssl
from urllib.parse import urlsplit

from ..security import nodes as peer_nodes

TIMEOUT_S = 15.0
MAX_BODY = 65536


class MeshError(RuntimeError):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status
        self.message = message


def _target(url: str) -> tuple[str, str, int, str]:
    """把 peer url 拆成 (scheme, host, port, base_path)。"""
    parts = urlsplit(str(url or ""))
    scheme = (parts.scheme or "https").lower()
    host = parts.hostname or ""
    if not host:
        raise MeshError(400, "对端地址无效")
    port = parts.port or (443 if scheme == "https" else 80)
    base = parts.path.rstrip("/")
    return scheme, host, port, base


def call(url: str, path: str, *, token: str = "", method: str = "GET",
         body: dict | None = None, expected_fp: str = "",
         timeout: float = TIMEOUT_S) -> tuple[int, dict, str]:
    """JSON 请求；TLS 只做指纹比对（与 security/nodes.py 同一策略）。"""
    status, payload, fp = peer_nodes.request(
        url, method, path, body=body, token=token,
        expected_fingerprint=expected_fp, timeout=timeout)
    if status != 200:
        raise MeshError(status, str((payload or {}).get("error") or f"HTTP {status}"))
    return status, payload or {}, fp


def challenge(url: str, node: dict, expected_fp: str = "") -> dict:
    _, payload, _ = call(url, "/api/mesh/challenge", method="POST",
                         body={"node": node}, expected_fp=expected_fp)
    return payload


def authenticate(url: str, *, node_id: str, node_name: str, account,
                 client_fp: str, expected_fp: str = "",
                 want_control: bool = True, client_url: str = "") -> dict:
    """向对端证明「同用户名（读）」与「同口令（控制）」，返回会话与对端信息。

    ``url`` 是要连接的对方地址；``client_url`` 是本机在网络入口上的地址，
    写进认证报文供对端持久化（不能拿对方地址冒充自己）。
    """
    payload = challenge(url, {"id": node_id, "name": node_name}, expected_fp)
    nonce = str(payload.get("nonce") or "")
    server_id = str((payload.get("node") or {}).get("id") or "")
    if not nonce or not server_id:
        raise MeshError(502, "对端挑战响应缺少 nonce/node")
    read_proof = account.proof("read", nonce, node_id, client_fp, server_id)
    control_proof = (account.proof("control", nonce, node_id, client_fp, server_id)
                     if want_control else "")
    body = {
        "nonce": nonce,
        "node": {"id": node_id, "name": node_name, "url": str(client_url or ""),
                 "fp": client_fp},
        "read_proof": read_proof,
        "control_proof": control_proof,
    }
    _, reply, fp = call(url, "/api/mesh/authenticate", method="POST", body=body,
                        expected_fp=expected_fp)
    token = str(reply.get("token") or "")
    if not token:
        raise MeshError(502, "对端没有返回 mesh 会话")
    server_proof = str(reply.get("server_proof") or "")
    expect = account.server_proof(nonce=nonce, client_id=node_id,
                                  client_fp=client_fp, server_id=server_id)
    if not hmac.compare_digest(server_proof, expect):
        raise MeshError(403, "对端无法证明同组身份")
    if expected_fp and fp and not hmac.compare_digest(fp.upper(), str(expected_fp).upper()):
        raise MeshError(400, "对端证书指纹与记录不一致")
    reply["tls_fp"] = fp
    return reply


def services(url: str, token: str, expected_fp: str = "") -> list[dict]:
    _, payload, _ = call(url, "/api/mesh/services", token=token,
                         expected_fp=expected_fp)
    return [s for s in (payload.get("services") or []) if isinstance(s, dict)]


def open_tunnel(url: str, token: str, service: str, expected_fp: str = "",
                timeout: float = TIMEOUT_S) -> tuple[ssl.SSLSocket, str]:
    """建一条隧道字节流；成功后不能再按 HTTP 解析，直接对拷。"""
    scheme, host, port, base = _target(url)
    body = json.dumps({"service": service}, ensure_ascii=False).encode("utf-8")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    raw = socket.create_connection((host, port), timeout=timeout)
    if scheme != "https":
        sock = raw
        fp = ""
    else:
        sock = ctx.wrap_socket(raw, server_hostname=host)
        der = sock.getpeercert(binary_form=True) or b""
        fp = hashlib.sha256(der).hexdigest().upper()
        if expected_fp and not hmac.compare_digest(fp, str(expected_fp).upper()):
            sock.close()
            raise MeshError(400, "对端证书指纹与记录不一致")
    head = (
        f"POST {base}/api/mesh/tunnel HTTP/1.1\r\n"
        f"Host: {host}:{port}\r\n"
        f"Authorization: Bearer {token}\r\n"
        f"Content-Type: application/json\r\n"
        f"Content-Length: {len(body)}\r\n"
        f"Accept: application/json\r\n"
        f"Connection: keep-alive\r\n\r\n"
    ).encode("latin-1")
    try:
        sock.sendall(head + body)
    except OSError as exc:
        sock.close()
        raise MeshError(502, f"隧道请求发送失败：{exc}") from exc
    buf = b""
    while b"\r\n\r\n" not in buf:
        if len(buf) > 16384:
            sock.close()
            raise MeshError(502, "隧道响应头过大")
        chunk = sock.recv(4096)
        if not chunk:
            sock.close()
            raise MeshError(502, "对端关闭了隧道连接")
        buf += chunk
    header, rest = buf.split(b"\r\n\r\n", 1)
    try:
        status = int(header.split(b" ", 2)[1])
    except (IndexError, ValueError):
        sock.close()
        raise MeshError(502, "隧道响应不是合法 HTTP")
    if status != 200:
        detail = ""
        try:
            detail = json.loads(rest.decode("utf-8", "replace") or "{}").get("error", "")
        except (ValueError, TypeError):
            detail = rest[:120].decode("utf-8", "replace")
        sock.close()
        raise MeshError(status, str(detail or f"HTTP {status}"))
    sock.settimeout(None)
    if rest:                                   # 理论上没有，但上游若抢发就先还给调用方
        sock._mozu_pending = rest              # type: ignore[attr-defined]
    return sock, fp
