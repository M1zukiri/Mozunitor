"""LAN UDP 发现：公告报文、候选表与 Tailnet 枚举。

协议见 docs/SPEC-1.2.md §4.2 与 temp/INTERFACES-1.2.md §A3：每 `interval_s` 向
`255.255.255.255` 与本机各 IPv4 的 /24 广播地址各发一条 JSON 公告（≤2 KiB、`proto:1`）；
接收端绑定 `0.0.0.0:<bind_port>`，只收 RFC1918 / CGNAT 来源（`allow_loopback` 仅测试放行回环），
每来源 1 条/2 s，按 id 去重、TTL 30 s、最多 64 个候选。本模块不依赖 `monitor_server`：
Tailnet 枚举由调用方注入，探测默认走 `mozunitor.security.nodes.request`。
"""
from __future__ import annotations

import errno
import ipaddress
import json
import socket
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass

from ..security import nodes

# 对外约定常量（temp/INTERFACES-1.2.md §A3）
DEFAULT_DISCOVERY_PORT = 38090
DEFAULT_INTERVAL_S = 10.0
CANDIDATE_TTL_S = 90.0
MAX_CANDIDATES = 64
MAX_ANNOUNCE_BYTES = 2048

# 报文与安全阈值
ANNOUNCE_PROTO = 1
MAX_TS_SKEW_S = 120.0
SOURCE_RATE_S = 2.0
TAILNET_INTERVAL_S = 60.0
RECV_TIMEOUT_S = 0.5
STOP_JOIN_S = 2.0
_MIN_PORT = 1024
_MAX_PORT = 65535
_MAX_NODE_ID = 64
_MAX_NAME = 64
_MAX_VERSION = 32
_MAX_FP = 128
_BROADCAST_ADDR = "255.255.255.255"
_LOOPBACK_ADDR = "127.0.0.1"
_WSAEMSGSIZE = 10040  # Windows 上 UDP 报文超出接收缓冲区

_RFC1918_NETS = (
    ipaddress.IPv4Network("10.0.0.0/8"),
    ipaddress.IPv4Network("172.16.0.0/12"),
    ipaddress.IPv4Network("192.168.0.0/16"),
)
_CGNAT_NET = ipaddress.IPv4Network("100.64.0.0/10")


@dataclass(frozen=True, slots=True)
class DiscoveryOptions:
    node_id: str
    node_name: str
    version: str
    port: int
    tls_fp: str
    bind_port: int = DEFAULT_DISCOVERY_PORT
    interval_s: float = DEFAULT_INTERVAL_S
    allow_loopback: bool = False   # 仅测试用：允许 127.0.0.1 来源并额外向回环发公告


# ------------------------------------------------------------------ 报文编解码
def build_announce(opts: DiscoveryOptions) -> bytes:
    """构造一条公告报文；字段截断到上限，保证远小于 2 KiB。"""
    payload = {
        "moz": 1,
        "proto": ANNOUNCE_PROTO,
        "id": str(opts.node_id)[:_MAX_NODE_ID],
        "name": str(opts.node_name)[:_MAX_NAME],
        "version": str(opts.version)[:_MAX_VERSION],
        "port": int(opts.port),
        "tls_fp": str(opts.tls_fp)[:_MAX_FP],
        "ts": time.time(),
    }
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def parse_announce(raw: bytes, src_ip: str, *, now: float | None = None,
                   allow_loopback: bool = False) -> dict | None:
    """校验一条公告并归一化；非法（来源/大小/编码/字段/时间戳）返回 None。"""
    if not isinstance(raw, (bytes, bytearray, memoryview)):
        return None
    if not raw or len(raw) > MAX_ANNOUNCE_BYTES:
        return None
    src = _source_address(src_ip, allow_loopback)
    if src is None:
        return None
    try:
        data = json.loads(bytes(raw))
    except (TypeError, ValueError):
        return None
    if not isinstance(data, dict):
        return None
    if not _is_proto_one(data.get("proto")):
        return None
    if "moz" in data and not _is_proto_one(data.get("moz")):
        return None
    timestamp = data.get("ts")
    if isinstance(timestamp, bool) or not isinstance(timestamp, (int, float)):
        return None
    current = time.time() if now is None else float(now)
    if abs(current - float(timestamp)) > MAX_TS_SKEW_S:
        return None
    fields = _clean_identity(data.get("id"), data.get("name"), data.get("version"),
                             data.get("port"), data.get("tls_fp"))
    if fields is None:
        return None
    return {**fields, "ip": str(src), "source": _source_kind(src), "last_seen": current}


def is_rfc1918_or_cgnat(ip: str) -> bool:
    """来源是否属于 10/8、172.16/12、192.168/16 或 100.64/10。"""
    addr = _parse_ipv4(ip)
    if addr is None:
        return False
    return addr in _CGNAT_NET or any(addr in net for net in _RFC1918_NETS)


def local_ipv4() -> list[str]:
    """本机非回环 IPv4：主机名解析 + 默认路由出口地址（UDP connect 不发包）。"""
    found: list[str] = []

    def _add(value: str) -> None:
        addr = _parse_ipv4(value)
        if addr is None or addr.is_loopback or addr.is_link_local:
            return
        if addr.is_unspecified or addr.is_multicast:
            return
        text = str(addr)
        if text not in found:
            found.append(text)

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            _add(info[4][0])
    except OSError:
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.connect(("8.8.8.8", 53))
            _add(probe.getsockname()[0])
    except OSError:
        pass
    return found


# ------------------------------------------------------------------ 字段校验
def _parse_ipv4(value) -> ipaddress.IPv4Address | None:
    try:
        addr = ipaddress.ip_address(str(value).strip())
    except (TypeError, ValueError):
        return None
    return addr if isinstance(addr, ipaddress.IPv4Address) else None


def _source_address(value, allow_loopback: bool) -> ipaddress.IPv4Address | None:
    """来源地址白名单：回环仅测试放行，其余必须是 RFC1918 / CGNAT。"""
    addr = _parse_ipv4(value)
    if addr is None:
        return None
    if addr.is_loopback:
        return addr if allow_loopback else None
    return addr if is_rfc1918_or_cgnat(str(addr)) else None


def _source_kind(addr: ipaddress.IPv4Address) -> str:
    return "tailnet" if addr in _CGNAT_NET else "lan"


def _is_proto_one(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and value == ANNOUNCE_PROTO


def _clean_port(value) -> int | None:
    if isinstance(value, bool):
        return None
    try:
        number = int(value)
    except (TypeError, ValueError):
        return None
    return number if _MIN_PORT <= number <= _MAX_PORT else None


def _valid_fingerprint(value: str) -> bool:
    # 指纹本身在认证阶段比对，这里只挡空值与畸形长度/控制字符。
    return bool(value) and len(value) <= _MAX_FP and value.isprintable()


def _clean_identity(node_id, name, version, port, tls_fp) -> dict | None:
    try:
        node_id = str(node_id or "").strip()
        name = str(name or "").strip()
        version = str(version or "").strip()
        tls_fp = str(tls_fp or "").strip()
    except (TypeError, ValueError):
        return None
    if not node_id or len(node_id) > _MAX_NODE_ID:
        return None
    port_number = _clean_port(port)
    if port_number is None or not _valid_fingerprint(tls_fp):
        return None
    return {"id": node_id, "name": name[:_MAX_NAME] or node_id,
            "version": version[:_MAX_VERSION], "port": port_number, "tls_fp": tls_fp}


def _http_candidate(payload: dict, ip: str, source: str, now: float) -> dict | None:
    """把 `/api/mesh/announce` 的 HTTP 报文归一化成候选（也接受已归一化 dict）。"""
    node = payload.get("node")
    if isinstance(node, dict):
        if not _is_proto_one(payload.get("proto")):
            return None
        fields = _clean_identity(node.get("id"), node.get("name"), node.get("version"),
                                 payload.get("port"), payload.get("tls_fp"))
    else:
        fields = _clean_identity(payload.get("id"), payload.get("name"),
                                 payload.get("version"), payload.get("port"),
                                 payload.get("tls_fp"))
    if fields is None:
        return None
    return {**fields, "ip": ip, "source": source, "last_seen": now}


def _tailnet_ip(item) -> str | None:
    """从 lister 的 (名称, IP) 元组里取出 CGNAT 地址（兼容两项顺序颠倒）。"""
    if not isinstance(item, (tuple, list)) or len(item) != 2:
        return None
    for part in item:
        addr = _parse_ipv4(part)
        if addr is not None and addr in _CGNAT_NET:
            return str(addr)
    return None


def _probe_announce_http(url: str) -> dict | None:
    """默认探测：带证书指纹的 GET /api/mesh/announce，200 时返回报文。"""
    try:
        status, payload, _fingerprint = nodes.request(url, "GET", "/api/mesh/announce")
    except Exception:  # noqa: BLE001  不可达/握手失败一律当作未发现
        return None
    return payload if status == 200 and isinstance(payload, dict) else None


# ------------------------------------------------------------------ 发现实例
class Discovery:
    """UDP 广播收发 + 候选表；后台线程均为 daemon，`stop()` 置事件并关 socket。"""

    def __init__(self, opts: DiscoveryOptions, *,
                 on_candidate: Callable[[dict], None] | None = None,
                 probe_announce: Callable[[str], dict | None] | None = None,
                 tailscale_lister: Callable[[], list[tuple[str, str]]] | None = None):
        self.opts = opts
        self._on_candidate = on_candidate
        self._probe_announce = probe_announce or _probe_announce_http
        self._tailscale_lister = tailscale_lister
        self._lock = threading.RLock()
        self._send_lock = threading.Lock()
        self._stop = threading.Event()
        self._candidates: dict[str, dict] = {}
        self._source_seen: dict[str, float] = {}
        self._threads: list[threading.Thread] = []
        self._recv_sock: socket.socket | None = None
        self._send_sock: socket.socket | None = None
        self.dropped = 0   # 丢弃计数：超大/畸形/公网来源/限速（SPEC §5）

    # -------------------------------------------------------------- 生命周期
    def start(self) -> None:
        """绑定接收端口并启动 daemon 线程；端口占用等错误原样抛出。"""
        if any(thread.is_alive() for thread in self._threads):
            return
        recv_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            recv_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            recv_sock.bind(("0.0.0.0", int(self.opts.bind_port)))
            recv_sock.settimeout(RECV_TIMEOUT_S)
            send_sock = _new_send_socket()
        except OSError:
            recv_sock.close()
            raise
        self._stop.clear()
        self._recv_sock = recv_sock
        self._send_sock = send_sock
        threads = [
            threading.Thread(target=self._recv_loop, daemon=True,
                             name="mozunitor-discovery-recv"),
            threading.Thread(target=self._announce_loop, daemon=True,
                             name="mozunitor-discovery-announce"),
        ]
        if self._tailscale_lister is not None:
            threads.append(threading.Thread(target=self._tailnet_loop, daemon=True,
                                            name="mozunitor-discovery-tailnet"))
        self._threads = threads
        for thread in threads:
            thread.start()

    def stop(self) -> None:
        """停止线程并关闭 socket；可重复调用。"""
        self._stop.set()
        recv_sock, self._recv_sock = self._recv_sock, None
        send_sock, self._send_sock = self._send_sock, None
        for sock in (recv_sock, send_sock):
            if sock is None:
                continue
            try:
                sock.close()
            except OSError:
                pass
        current = threading.current_thread()
        for thread in self._threads:
            if thread is not current:
                thread.join(timeout=STOP_JOIN_S)
        self._threads = [thread for thread in self._threads if thread.is_alive()]

    def announce_now(self) -> None:
        """立即广播一条公告；未 start 时用临时 socket 发送。"""
        data = build_announce(self.opts)
        targets = self._announce_targets()
        sock = self._send_sock
        transient = sock is None
        if transient:
            try:
                sock = _new_send_socket()
            except OSError:
                return
        try:
            with self._send_lock:
                for target in targets:
                    try:
                        sock.sendto(data, target)
                    except OSError:
                        continue   # 某块网卡不可用不影响其他目标
        finally:
            if transient:
                try:
                    sock.close()
                except OSError:
                    pass

    # -------------------------------------------------------------- 候选表
    def snapshot(self) -> list[dict]:
        """候选列表的只读拷贝（同时清理过期项）。"""
        self._prune(time.time())
        with self._lock:
            return [dict(candidate) for candidate in self._candidates.values()]

    def add_manual(self, ip: str, port: int) -> dict | None:
        """手动添加候选（广播/防火墙兜底）；地址或端口非法返回 None。"""
        addr = _parse_ipv4(ip)
        if addr is None or addr.is_unspecified or addr.is_multicast:
            return None
        # 手动添加也只接受局域网/Tailnet 地址（SPEC §4.2 的范围约束）。
        if not is_rfc1918_or_cgnat(str(addr)) and not (
                self.opts.allow_loopback and addr.is_loopback):
            return None
        port_number = _clean_port(port)
        if port_number is None:
            return None
        now = time.time()
        candidate = {"id": f"manual:{addr}:{port_number}", "name": str(addr),
                     "version": "", "port": port_number, "tls_fp": "", "ip": str(addr),
                     "source": "manual", "last_seen": now}
        return self._accept(candidate)

    # -------------------------------------------------------------- 线程体
    def _recv_loop(self) -> None:
        sock = self._recv_sock
        if sock is None:   # start/stop 竞争：socket 已关闭就直接退出
            return
        while not self._stop.is_set():
            try:
                raw, addr = sock.recvfrom(MAX_ANNOUNCE_BYTES + 1)
            except socket.timeout:
                self._prune(time.time())
                continue
            except OSError as exc:
                # Windows 对超长 UDP 报文抛 WSAEMSGSIZE；只丢这一条，线程继续。
                if getattr(exc, "winerror", None) == _WSAEMSGSIZE or exc.errno == errno.EMSGSIZE:
                    self.dropped += 1
                    continue
                break
            now = time.time()
            source = str(addr[0])
            if not self._rate_ok(source, now):
                self.dropped += 1
                continue
            candidate = parse_announce(raw, source, now=now,
                                       allow_loopback=self.opts.allow_loopback)
            if candidate is None:
                self.dropped += 1
                self._prune(now)
                continue
            self._accept(candidate)
            self._prune(now)

    def _announce_loop(self) -> None:
        while not self._stop.is_set():
            self.announce_now()
            self._stop.wait(max(0.1, float(self.opts.interval_s)))

    def _tailnet_loop(self) -> None:
        while not self._stop.is_set():
            try:
                self._sweep_tailnet()
            except Exception:  # noqa: BLE001  枚举失败不影响 LAN 广播
                pass
            self._stop.wait(TAILNET_INTERVAL_S)

    # -------------------------------------------------------------- 内部实现
    def _announce_targets(self) -> list[tuple[str, int]]:
        port = int(self.opts.bind_port)
        raw_targets = [(_BROADCAST_ADDR, port)]
        for ip in local_ipv4():
            octets = ip.split(".")
            if len(octets) == 4:
                raw_targets.append((".".join(octets[:3] + ["255"]), port))
        if self.opts.allow_loopback:
            raw_targets.append((_LOOPBACK_ADDR, port))
        targets: list[tuple[str, int]] = []
        for target in raw_targets:
            if target not in targets:
                targets.append(target)
        return targets

    def _sweep_tailnet(self) -> None:
        if self._tailscale_lister is None:
            return
        try:
            items = self._tailscale_lister() or []
        except Exception:  # noqa: BLE001  没装/没登录 tailscale 当作没有
            return
        for item in items:
            ip = _tailnet_ip(item)
            if ip is None:
                continue   # 只取 100.64.0.0/10
            url = f"https://{ip}:{int(self.opts.port)}"
            payload = self._probe(url)
            candidate = _http_candidate(payload, ip, "tailnet", time.time())
            if candidate is not None:
                self._accept(candidate)

    def _probe(self, url: str) -> dict | None:
        try:
            payload = self._probe_announce(url)
        except Exception:  # noqa: BLE001  探测异常按不可达处理
            return None
        return payload if isinstance(payload, dict) else None

    def _rate_ok(self, source: str, now: float) -> bool:
        with self._lock:
            last = self._source_seen.get(source, 0.0)
            if now - last < SOURCE_RATE_S:
                return False
            self._source_seen[source] = now
            return True

    def _accept(self, candidate: dict) -> dict:
        # 广播会从本机网卡绕回来：自己的公告不进候选表，否则面板会把自己当成可添加设备。
        if str(candidate.get("id") or "") == str(self.opts.node_id or ""):
            return dict(candidate)
        stored = self._upsert(candidate)
        callback = self._on_candidate
        if callback is not None:
            try:
                callback(dict(stored))
            except Exception:  # noqa: BLE001  回调异常不影响发现线程
                pass
        return stored

    def _upsert(self, candidate: dict) -> dict:
        now_key = str(candidate.get("id") or "")
        with self._lock:
            if now_key not in self._candidates and len(self._candidates) >= MAX_CANDIDATES:
                oldest = min(self._candidates,
                             key=lambda key: self._candidates[key].get("last_seen", 0.0))
                del self._candidates[oldest]
            self._candidates[now_key] = dict(candidate)
            return dict(self._candidates[now_key])

    def _prune(self, now: float) -> None:
        with self._lock:
            stale = [key for key, candidate in self._candidates.items()
                     if now - float(candidate.get("last_seen") or 0.0) > CANDIDATE_TTL_S]
            for key in stale:
                del self._candidates[key]
            if len(self._source_seen) > 256:
                for source, seen in list(self._source_seen.items()):
                    if now - seen > SOURCE_RATE_S * 8:
                        del self._source_seen[source]


def _new_send_socket() -> socket.socket:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    except OSError:
        sock.close()
        raise
    return sock
