"""1.2 本机端口隧道：把已认证节点暴露的服务映射到 127.0.0.1 的本地端口。

每个本地端口一个监听线程；每个进来的 TCP 连接开一条到对端的隧道字节流。
端口默认沿用服务声明端口，冲突顺延，可在面板里覆盖；映射落 `.state/mesh/ports.json`。
"""
from __future__ import annotations

import json
import os
import socket
import threading
import time
from pathlib import Path

from . import client as mesh_client

BUF = 65536
MAX_PORT_TRIES = 100


def _pump(src: socket.socket, dst: socket.socket, done: threading.Event) -> None:
    """单向对拷；结束时只半关闭对端写方向，不整关（HTTP 长连接与 WS 都靠这点）。"""
    try:
        while True:
            data = src.recv(BUF)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass
        done.set()


def _pipe(a: socket.socket, b: socket.socket) -> None:
    done = threading.Event()
    threading.Thread(target=_pump, args=(a, b, done), daemon=True).start()
    _pump(b, a, done)


class LocalTunnel:
    """一条 `127.0.0.1:<port>` → 对端服务 的监听。"""

    def __init__(self, peer_id: str, peer_url: str, service: str, port: int,
                 opener, bind: str = "127.0.0.1", default_port: int | None = None):
        self.peer_id = peer_id
        self.peer_url = peer_url
        self.service = service
        self.port = int(port)
        self.default_port = int(default_port) if default_port else int(port)
        self.bind = bind
        self._opener = opener                 # (peer_id, peer_url, service) -> socket
        self._srv: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()
        self.state = "starting"
        self.last_error = ""
        self.connections = 0
        self.started_at = time.time()

    # ---------------------------------------------------------------- 生命周期
    def start(self) -> bool:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            srv.bind((self.bind, self.port))
            srv.listen(64)
        except OSError as exc:
            self.state = "error"
            self.last_error = f"监听 {self.bind}:{self.port} 失败：{exc}"
            try:
                srv.close()
            except OSError:
                pass
            return False
        srv.settimeout(1.0)
        self._srv = srv
        self.state = "listening"
        self.last_error = ""
        self._thread = threading.Thread(target=self._accept_loop, daemon=True,
                                        name=f"mesh-{self.peer_id}-{self.service}")
        self._thread.start()
        return True

    def stop(self) -> None:
        self._stop.set()
        if self._srv is not None:
            try:
                self._srv.close()
            except OSError:
                pass
        if self._thread is not None:
            self._thread.join(timeout=3)
        self.state = "stopped"

    def _accept_loop(self) -> None:
        assert self._srv is not None
        while not self._stop.is_set():
            try:
                conn, _peer = self._srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            self.connections += 1
            threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn: socket.socket) -> None:
        up = None
        try:
            up = self._opener(self.peer_id, self.peer_url, self.service)
            pending = getattr(up, "_mozu_pending", b"")
            if pending:
                conn.sendall(pending)
            _pipe(conn, up)
        except Exception as exc:                       # noqa: BLE001 —— 一次连接失败不该杀死监听
            self.last_error = f"{type(exc).__name__}: {exc}"
            try:
                conn.close()
            except OSError:
                pass
            return
        finally:
            if up is not None:
                try:
                    up.close()
                except OSError:
                    pass

    def status(self) -> dict:
        return {"peer": self.peer_id, "service": self.service, "local_port": self.port,
                "default_port": self.default_port,
                "state": self.state, "last_error": self.last_error,
                "connections": self.connections}


class PortAllocator:
    """端口映射：覆盖值来自面板，自动分配值持久化；默认沿用声明端口、冲突顺延。"""

    def __init__(self, path: Path):
        self.path = Path(path)
        self._lock = threading.RLock()
        self._data = {"overrides": {}, "assigned": {}}
        self._load()

    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return
        if not isinstance(raw, dict):
            return
        for key in ("overrides", "assigned"):
            value = raw.get(key)
            if isinstance(value, dict):
                self._data[key] = {str(k): dict(v) for k, v in value.items()
                                   if isinstance(v, dict)}

    def _save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_name(self.path.name + ".tmp")
            tmp.write_text(json.dumps(self._data, ensure_ascii=False, indent=2),
                           encoding="utf-8")
            os.replace(tmp, self.path)
        except OSError:
            pass

    def override(self, peer_id: str, service: str, port: int | None) -> None:
        with self._lock:
            row = self._data["overrides"].setdefault(peer_id, {})
            if port is None:
                row.pop(service, None)
            else:
                row[service] = int(port)
            self._data["assigned"].get(peer_id, {}).pop(service, None)
            self._save()

    def overrides(self) -> dict:
        with self._lock:
            return {p: dict(v) for p, v in self._data["overrides"].items()}

    def override_for(self, peer_id: str, service: str) -> int | None:
        with self._lock:
            value = (self._data["overrides"].get(str(peer_id)) or {}).get(str(service))
        return int(value) if isinstance(value, int) else None

    def assign(self, peer_id: str, service: str, desired: int,
               taken: set[int]) -> int:
        with self._lock:
            fixed = (self._data["overrides"].get(peer_id) or {}).get(service)
            if isinstance(fixed, int) and fixed > 0:
                self._remember(peer_id, service, fixed)
                return fixed
            previous = (self._data["assigned"].get(peer_id) or {}).get(service)
            candidates = [desired]
            if isinstance(previous, int):
                candidates.insert(0, previous)
            for port in candidates:
                if self._free(port, taken):
                    self._remember(peer_id, service, port)
                    return port
            port = desired
            for _ in range(MAX_PORT_TRIES):
                port += 1
                if port > 65535:
                    port = 1024
                    continue
                if self._free(port, taken):
                    self._remember(peer_id, service, port)
                    return port
            raise RuntimeError(f"没有可用端口（{peer_id}/{service}）")

    @staticmethod
    def _free(port: int, taken: set[int]) -> bool:
        if port in taken or port < 1024:
            return False
        probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            probe.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False
        finally:
            probe.close()

    def _remember(self, peer_id: str, service: str, port: int) -> None:
        self._data["assigned"].setdefault(peer_id, {})[service] = int(port)
        self._save()


class TunnelManager:
    """按「已认证 + 有控制权」的节点目录重建本地监听；由后台线程周期调用 reconcile。"""

    def __init__(self, *, bind: str, allocator: PortAllocator,
                 get_peers, auth, catalog, max_ports: int = 128,
                 on_event=None):
        self.bind = bind
        self.allocator = allocator
        self.get_peers = get_peers
        self.auth = auth
        self.catalog = catalog
        self.max_ports = int(max_ports)
        self.on_event = on_event
        self._lock = threading.RLock()
        self._tunnels: dict[tuple[str, str], LocalTunnel] = {}
        self._applied: dict[tuple[str, str], int | None] = {}
        self._errors: dict[str, str] = {}

    # ---------------------------------------------------------------- 编排
    def reconcile(self) -> None:
        # 不按「上次是否在线」过滤：对端重启后旧 token 失效、在线标记为 False，
        # 若因此跳过尝试就永远等不到自愈；失败会记进 _errors，代价只是一次超时。
        peers = [p for p in (self.get_peers() or [])
                 if str(p.get("scope") or "") == "write"]
        desired: set[tuple[str, str]] = set()
        taken = set()
        with self._lock:
            for key, tun in self._tunnels.items():
                if tun.state == "listening" and key[0] in {str(p.get("id")) for p in peers}:
                    taken.add(tun.port)
        for peer in peers:
            pid = str(peer.get("id") or "")
            if not pid:
                continue
            try:
                token_info = self.auth(peer)
                items = self.catalog(peer, token_info)
            except Exception as exc:                    # noqa: BLE001
                with self._lock:
                    self._errors[pid] = f"{type(exc).__name__}: {exc}"
                continue
            with self._lock:
                self._errors.pop(pid, None)
            for item in items:
                service = str(item.get("id") or "")
                if not service:
                    continue
                desired.add((pid, service))
                override = self.allocator.override_for(pid, service)
                existing = self._tunnels.get((pid, service))
                if existing is not None:
                    # 面板改了端口覆盖：先拆旧监听，下一轮按新端口重建。
                    if self._applied.get((pid, service)) != override:
                        existing.stop()
                        self._tunnels.pop((pid, service), None)
                    else:
                        taken.add(existing.port)
                        continue
                if len(self._tunnels) >= self.max_ports:
                    with self._lock:
                        self._errors[pid] = "隧道端口数已达上限"
                    break
                try:
                    port = self.allocator.assign(
                        pid, service, int(item.get("port") or 0) or 1024, taken)
                except Exception as exc:                # noqa: BLE001
                    with self._lock:
                        self._errors[pid] = str(exc)
                    continue
                self._applied[(pid, service)] = override
                taken.add(port)
                opener = self._make_opener(peer, service)
                default_port = int(item.get("port") or 0) or port
                tun = LocalTunnel(pid, str(peer.get("url") or ""), service, port,
                                  opener, bind=self.bind, default_port=default_port)
                if tun.start():
                    self._tunnels[(pid, service)] = tun
                else:
                    with self._lock:
                        self._errors[pid] = tun.last_error
        with self._lock:
            for key in list(self._tunnels):
                if key not in desired:
                    self._tunnels.pop(key).stop()
            for pid in list(self._errors):
                if not any(str(p.get("id")) == pid for p in peers):
                    self._errors.pop(pid, None)

    def _make_opener(self, peer: dict, service: str):
        def _open(peer_id: str, peer_url: str, svc: str) -> socket.socket:
            token_info = self.auth(peer)
            sock, _fp = mesh_client.open_tunnel(
                peer_url, token_info["token"], svc,
                expected_fp=str(token_info.get("fp") or ""))
            return sock
        return _open

    # ---------------------------------------------------------------- 状态
    def status(self) -> list[dict]:
        with self._lock:
            rows = [t.status() for t in self._tunnels.values()]
            for pid, err in self._errors.items():
                rows.append({"peer": pid, "service": "", "local_port": None,
                             "default_port": None, "state": "error",
                             "last_error": err, "connections": 0})
            return sorted(rows, key=lambda r: (str(r.get("peer")), str(r.get("service"))))

    def stop_all(self) -> None:
        with self._lock:
            for tun in self._tunnels.values():
                tun.stop()
            self._tunnels.clear()
