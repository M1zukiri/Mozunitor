#!/usr/bin/env python3
"""1.2 mesh 回归：双（多）实例 —— 发现后认证、目录、隧道、端口覆盖、权限拒绝、重连。

用法::

    python tools/mesh_selftest.py

隔离实例：临时配置/状态/动作日志，端口 8311-8342；不碰真实 services.json 与 8090。
全 PASS 返回 0。
"""
from __future__ import annotations

import http.cookiejar
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
A_LOCAL, A_NET = 8311, 8312
B_LOCAL, B_NET = 8321, 8322
C_LOCAL, C_NET = 8331, 8332
D_LOCAL, D_NET = 8341, 8342
USER, PASSWORD = "meshuser01", "MeshPass123"
OTHER_USER, OTHER_PASSWORD = "otheruser01", "OtherPass123"
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    if not cond:
        FAILS.append(name)
    return bool(cond)


# ---------------------------------------------------------------- stub 服务
class StubHandler(BaseHTTPRequestHandler):
    def do_GET(self):                                    # noqa: N802
        body = b"STUB-OK"
        self.send_response(200)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_args):
        pass


def start_stub() -> tuple[ThreadingHTTPServer, int]:
    srv = ThreadingHTTPServer(("127.0.0.1", 0), StubHandler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, int(srv.server_address[1])


# ---------------------------------------------------------------- 实例
def build_config(path: Path, *, node_id: str, name: str, local_port: int,
                 net_port: int, services: list[dict]) -> None:
    cfg = {
        "listen": {"local": {"host": "127.0.0.1", "port": local_port},
                   "network": {"enabled": True, "mode": "lan", "bind": "127.0.0.1",
                               "port": net_port,
                               "allowed_cidrs": ["127.0.0.0/8"]}},
        "node": {"id": node_id, "name": name},
        "mesh": {"enabled": True, "discovery": {"enabled": False},
                 "tunnels": {"bind": "127.0.0.1"}},
        "peers": {"list": [], "discover": {"tailscale": False}},
        "forwards": {"bind": "127.0.0.1", "ports": []},
        "intervals": {"probe_local_ms": 1000, "sample_local_ms": 60000,
                      "sample_remote_ms": 60000, "peer_poll_ms": 800,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": services,
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def service_stub(stub_port: int) -> dict:
    return {
        "id": "stub", "name": "Stub", "group": "local", "tier": "core",
        "interface": {
            "version": 1,
            "lifecycle": {
                "status": {"probe": {"kind": "tcp", "host": "127.0.0.1",
                                     "port": stub_port}},
                "start": {"unsupported": "测试服务由测试进程持有"},
                "restart": {"unsupported": "测试服务由测试进程持有"},
                "stop": {"unsupported": "测试服务由测试进程持有"},
            },
            "mesh": {"expose": True, "target": f"127.0.0.1:{stub_port}",
                     "port": stub_port, "protocol": "tcp"},
        },
    }


def service_panel(port: int) -> dict:
    return {"id": "panel", "name": "Panel", "group": "local", "tier": "core",
            "probe": {"kind": "tcp", "host": "127.0.0.1", "port": port},
            "restart": {"kind": "none"}}


class Instance:
    def __init__(self, name: str, local_port: int):
        self.name = name
        self.local = local_port
        self.base = f"http://127.0.0.1:{local_port}"
        self.tmp = Path(tempfile.mkdtemp(prefix=f"mozu-mesh-{name}-"))
        self.cfg = self.tmp / "services.json"
        self.state = self.tmp / "state"
        self.proc: subprocess.Popen | None = None

    def start(self, services: list[dict], node_id: str) -> None:
        build_config(self.cfg, node_id=node_id, name=self.name,
                     local_port=self.local, net_port=self.local + 1,
                     services=services)
        env = dict(os.environ)
        env.update({
            "MOZU_CONFIG": str(self.cfg), "MOZU_STATE_DIR": str(self.state),
            "MOZU_ACTION_LOG": str(self.tmp / "actions.jsonl"),
            "MOZU_NET_CATEGORY": "Private", "MOZU_MESH_ALLOW_LOOPBACK": "1",
            "PYTHONIOENCODING": "utf-8",
        })
        out = (self.tmp / "server.log").open("ab")
        self.proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                                     cwd=str(ROOT), env=env, stdout=out, stderr=out)
        for _ in range(80):
            try:
                with urllib.request.urlopen(self.base + "/api/setup/status", timeout=1) as r:
                    if r.status == 200:
                        return
            except Exception:                            # noqa: BLE001
                time.sleep(0.25)
        raise RuntimeError(f"{self.name} 没有起来，见 {self.tmp / 'server.log'}")

    def stop(self) -> None:
        if self.proc is not None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()
            self.proc = None

    def token(self) -> str:
        for _ in range(40):
            try:
                return (self.state / "local-token").read_text(encoding="utf-8").strip()
            except OSError:
                time.sleep(0.1)
        return ""

    def req(self, method: str, path: str, *, body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=20) as resp:
                return resp.status, json.loads(resp.read() or b"{}")
        except urllib.error.HTTPError as exc:
            try:
                return exc.code, json.loads(exc.read() or b"{}")
            except (ValueError, OSError):
                return exc.code, {}
        except Exception as exc:                         # noqa: BLE001
            return -1, {"error": repr(exc)}

    def admin(self) -> dict:
        return {"X-Mozunitor-Local-Token": self.token()}


def settle(seconds: float = 6.0) -> None:
    time.sleep(seconds)


def http_get(port: int, timeout: float = 5.0) -> tuple[int, bytes]:
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read()
    except Exception as exc:                             # noqa: BLE001
        return -1, repr(exc).encode()


def find_tunnel(inst: Instance, peer_id: str, service: str = "stub") -> dict | None:
    _, payload = inst.req("GET", "/api/state", headers=inst.admin())
    for row in (payload.get("mesh") or {}).get("tunnels") or []:
        if row.get("peer") == peer_id and row.get("service") == service:
            return row
    return None


def main() -> int:
    print("=== mesh selftest (1.2) ===")
    stub_srv, stub_port = start_stub()
    a = Instance("node-a", A_LOCAL)
    b = Instance("node-b", B_LOCAL)
    c = Instance("node-c", C_LOCAL)
    d = Instance("node-d", D_LOCAL)
    try:
        a.start([service_stub(stub_port), service_panel(A_LOCAL)], "node-a")
        b.start([service_panel(B_LOCAL)], "node-b")
        c.start([service_panel(C_LOCAL)], "node-c")
        d.start([service_panel(D_LOCAL)], "node-d")
        check("四实例启动", True)

        for inst, user, pwd in ((a, USER, PASSWORD), (b, USER, PASSWORD),
                                (c, OTHER_USER, OTHER_PASSWORD),
                                (d, USER, "DiffPass123")):
            code, payload = inst.req("POST", "/api/setup/complete",
                                     body={"username": user, "password": pwd})
            check(f"初始化：{inst.name}", code == 200 and payload.get("account", {}).get("exists"),
                  str(code))

        # B 主动连 A：同用户名同口令 → write
        code, payload = b.req("POST", "/api/mesh/connect",
                              body={"ip": "127.0.0.1", "port": A_NET}, headers=b.admin())
        check("mesh：B 连接 A 成功", code == 200 and payload.get("peer"), str(payload)[:160])
        check("mesh：B 对 A 拿到控制权",
              (payload.get("peer") or {}).get("scope") == "write", str(payload)[:160])

        settle(7.0)
        row = find_tunnel(b, "node-a")
        check("隧道：B 生成 stub 本地端口", bool(row) and row.get("local_port"), str(row))
        if row and row.get("local_port"):
            code, body = http_get(int(row["local_port"]))
            check("隧道：经本地端口拿到 stub 内容",
                  code == 200 and body == b"STUB-OK", f"{code} {body[:40]!r}")

        _, apayload = a.req("GET", "/api/state", headers=a.admin())
        peers = (apayload.get("mesh") or {}).get("peers") or []
        check("mesh：A 面板看到 B（写权限）",
              any(p.get("id") == "node-b" and p.get("scope") == "write" for p in peers),
              str(peers)[:160])
        row_b = next((p for p in peers if p.get("id") == "node-b"), {})
        check("mesh：A 记录的是 B 的入口地址",
              row_b.get("url") == f"https://127.0.0.1:{B_NET}", str(row_b)[:120])
        check("mesh：A 不把自己注册成对端",
              all(p.get("id") != "node-a" for p in peers), str(peers)[:120])

        # 连接后对端快照进入「设备栏」：A 用 mesh 会话轮询 B 的 /api/node
        deadline = time.time() + 12
        snap_ok = False
        peer_row = {}
        while time.time() < deadline:
            _, sp = a.req("GET", "/api/state", headers=a.admin())
            peer_row = (sp.get("peers") or {}).get("node-b") or {}
            if peer_row.get("online"):
                snap_ok = True
                break
            time.sleep(0.5)
        check("设备栏：A 经 mesh 拉取 B 快照", snap_ok, str(peer_row)[:120])

        # 端口覆盖
        port_override = 8399
        code, _ = b.req("POST", "/api/mesh/port",
                        body={"peer": "node-a", "service": "stub",
                              "port": port_override}, headers=b.admin())
        check("端口：覆盖请求 200", code == 200, str(code))
        settle(7.0)
        code, body = http_get(port_override)
        check("端口：覆盖后新端口可用", code == 200 and body == b"STUB-OK",
              f"{code} {body[:40]!r}")

        # 同用户名不同口令 → 只读
        code, payload = d.req("POST", "/api/mesh/connect",
                              body={"ip": "127.0.0.1", "port": A_NET}, headers=d.admin())
        check("mesh：同用户名不同口令 → 只读",
              code == 200 and (payload.get("peer") or {}).get("scope") == "read",
              str(payload)[:160])
        settle(7.0)
        check("隧道：只读节点不建端口", find_tunnel(d, "node-a") is None)

        # 不同用户名 → 拒绝
        code, payload = c.req("POST", "/api/mesh/connect",
                              body={"ip": "127.0.0.1", "port": A_NET}, headers=c.admin())
        check("mesh：不同用户名被拒", code == 403, f"{code} {str(payload)[:80]}")

        # 忘记节点 → 端口撤掉
        code, _ = b.req("POST", "/api/mesh/forget", body={"id": "node-a"},
                        headers=b.admin())
        check("mesh：忘记节点 200", code == 200, str(code))
        settle(7.0)
        check("隧道：忘记后端口关闭", http_get(port_override)[0] == -1)
        _, sp = b.req("GET", "/api/state", headers=b.admin())
        check("设备栏：忘记后旧快照移除",
              "node-a" not in ((sp.get("peers") or {})), str(list((sp.get("peers") or {})))[:80])

        # A 重启后 B 不手动重连：巡检应凭 mesh 账号自动恢复端口
        a.stop()
        a.start([service_stub(stub_port), service_panel(A_LOCAL)], "node-a")
        deadline = time.time() + 25
        row = None
        while time.time() < deadline:
            row = find_tunnel(b, "node-a")
            if row and row.get("state") == "listening":
                break
            time.sleep(1.0)
        check("重连：A 重启后自动恢复端口（无需手动连接）",
              bool(row) and row.get("state") == "listening", str(row))
    finally:
        for inst in (a, b, c, d):
            inst.stop()
        stub_srv.shutdown()
        stub_srv.server_close()
    print(f"\n=== {'全部 PASS' if not FAILS else '存在失败'}（{len(FAILS)} 项失败）===")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
