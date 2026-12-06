#!/usr/bin/env python3
"""P2 HTTP 管线回归：隔离实例 + 真实请求。

用法::

    python tools\\security_http_selftest.py

覆盖：回环也要登录、旧通道 410、初始化/登录/launch、CSRF、Origin、Host、
Content-Type、本地 token、登录限流、凭据不落明文。全 PASS 返回 0。
不起真实配置、不碰 8090、不写真实 .state。
"""
from __future__ import annotations

import http.cookiejar
import json
import os
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PORT = 8123
PORT_NET = 8124
BASE = f"http://127.0.0.1:{PORT}"
LAUNCH = "TESTLAUNCH"
PASSWORD = "password123"
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    if not cond:
        FAILS.append(name)
    return bool(cond)


def build_config(path: Path) -> None:
    cfg = {
        "listen": {"host": "127.0.0.1", "port": PORT},
        "node": {"id": "http-selftest", "name": "HTTP-Selftest"},
        "peers": {"list": [{"id": "node-b", "url": "https://127.0.0.1:8134"}],
                  "discover": {"tailscale": False}},
        "access": {"tokens_file": ".state/access-tokens.json"},
        "forwards": {"bind": "127.0.0.1",
                     "ports": [{"service": "panel", "port": PORT + 20, "to": PORT}]},
        "intervals": {"probe_local_ms": 5000, "sample_local_ms": 60000,
                      "peer_poll_ms": 500,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": [{"id": "panel", "name": "面板", "group": "local", "tier": "core",
                      "probe": {"kind": "tcp", "host": "127.0.0.1", "port": PORT},
                      "restart": {"kind": "none"}}],
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


class Client:
    def __init__(self, base: str | None = None, ctx=None):
        self.base = base or BASE
        self.jar = http.cookiejar.CookieJar()
        handlers = [urllib.request.ProxyHandler({}),
                    urllib.request.HTTPCookieProcessor(self.jar)]
        if ctx is not None:
            handlers.insert(0, urllib.request.HTTPSHandler(context=ctx))
        self.opener = urllib.request.build_opener(*handlers)

    def req(self, method: str, path: str, *, body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers=hdrs)
        try:
            with self.opener.open(req, timeout=15) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers), exc.read()
        except Exception as exc:  # noqa: BLE001
            return -1, {}, repr(exc).encode()


def main() -> int:
    print("=== security http selftest (1.3.18 check) ===")
    tmp = Path(tempfile.mkdtemp(prefix="mozu-p2-"))
    cfg = tmp / "services.json"
    state = tmp / "state"
    build_config(cfg)
    env = dict(os.environ)
    env.update({
        "MOZU_CONFIG": str(cfg),
        "MOZU_DATA_DIR": str(tmp),
        "MOZU_STATE_DIR": str(state),
        "MOZU_LAUNCH_TOKEN": LAUNCH,
        "MOZU_ACTION_LOG": str(tmp / "actions.jsonl"),
        "MOZU_NET_CATEGORY": "Private",
        "MOZU_NO_ELEVATE": "1",
        "MOZU_NO_AUTOSTART": "1",
        "MOZU_STARTUP_DIR": str(tmp / "startup"),
        "PYTHONIOENCODING": "utf-8",
    })
    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    proc_b = None
    try:
        up = False
        for _ in range(40):
            try:
                with urllib.request.urlopen(BASE + "/api/setup/status", timeout=1) as r:
                    if r.status == 200:
                        up = True
                        break
            except Exception:  # noqa: BLE001
                time.sleep(0.25)
        if not check("实例启动", up):
            return 1

        anon = Client()
        code, _, body = anon.req("GET", "/api/setup/status")
        payload = json.loads(body)
        check("初始化：needs_setup=true", code == 200 and payload.get("needs_setup") is True)
        code, _, _ = anon.req("GET", "/api/state")
        check("回归：回环未登录 401", code == 401, str(code))
        code, _, _ = anon.req("POST", "/api/auth", body={"user": "x"})
        check("回归：旧 /api/auth 410", code == 410, str(code))
        code, _, _ = anon.req("GET", "/api/credentials")
        check("回归：旧 /api/credentials 410", code == 410, str(code))

        code, _, body = anon.req("POST", "/api/setup/complete",
                                 body={"password": "short"})
        check("初始化：弱口令 400", code == 400, str(code))
        code, hdr, body = anon.req("POST", "/api/setup/complete",
                                   body={"password": PASSWORD})
        d = json.loads(body)
        check("初始化：设置口令 200 + 会话", code == 200 and d.get("ok"), str(code))
        csrf = d.get("csrf") or ""
        check("会话：拿到 CSRF", bool(csrf))

        code, _, _ = anon.req("GET", "/api/state")
        check("回归：初始化后可读状态", code == 200, str(code))

        code, _, _ = anon.req("POST", "/api/settings",
                              body={"section": "ui", "values": {"mobile_hide_optional": True}})
        check("CSRF：无 token 写请求 403", code == 403, str(code))
        code, _, _ = anon.req("POST", "/api/settings",
                              body={"section": "ui", "values": {"mobile_hide_optional": True}},
                              headers={"X-Mozunitor-CSRF": csrf})
        check("CSRF：带 token 写请求 200", code == 200, str(code))
        code, _, _ = anon.req("POST", "/api/settings",
                              body={"section": "ui", "values": {"mobile_hide_optional": True}},
                              headers={"X-Mozunitor-CSRF": csrf,
                                       "Origin": "http://evil.example"})
        check("CSRF：跨源 Origin 403", code == 403, str(code))
        code, _, _ = anon.req("POST", "/api/settings",
                              body={"section": "ui", "values": {"mobile_hide_optional": True}},
                              headers={"X-Mozunitor-CSRF": csrf,
                                       "Content-Type": "text/plain"})
        check("CSRF：text/plain 415", code == 415, str(code))
        code, _, _ = anon.req("GET", "/api/state", headers={"Host": "evil.example"})
        check("Host：伪造 Host 403", code == 403, str(code))

        fresh = Client()
        code, _, body = fresh.req("POST", "/api/session/launch", body={"token": LAUNCH})
        d = json.loads(body)
        check("launch：launch token 换 admin 会话", code == 200 and d.get("scope") == "admin", str(code))

        local_tok = (state / "local-token").read_text(encoding="utf-8").strip()
        local_client = Client()
        code, _, _ = local_client.req("GET", "/api/security",
                                      headers={"X-Mozunitor-Local-Token": local_tok})
        check("本地 token：可进 admin 路由", code == 200, str(code))

        code, _, body = local_client.req("GET", "/api/elevation",
                                         headers={"X-Mozunitor-Local-Token": local_tok})
        elev = json.loads(body)
        check("提权：可读取状态", code == 200 and elev.get("admin") is False
              and elev.get("elevate_on_start") is False, str(elev)[:120])
        code, _, body = local_client.req(
            "POST", "/api/elevation", body={"elevate_on_start": True},
            headers={"X-Mozunitor-Local-Token": local_tok})
        elev = json.loads(body)
        check("提权：可保存启动时提权", code == 200
              and elev.get("elevate_on_start") is True, str(elev)[:120])
        code, _, body = local_client.req(
            "POST", "/api/elevation", body={"elevate_now": True},
            headers={"X-Mozunitor-Local-Token": local_tok})
        elev = json.loads(body)
        check("提权：测试环境拒绝立即提权", code == 409
              and "禁用" in str(elev.get("error")), str(elev)[:120])

        code, _, body = local_client.req("GET", "/api/startup",
                                         headers={"X-Mozunitor-Local-Token": local_tok})
        start = json.loads(body)
        check("启动项：默认后台启动、未装自启", code == 200
              and start.get("start_in_background") is True
              and start.get("autostart") is False, str(start)[:120])
        code, _, body = local_client.req(
            "POST", "/api/startup", body={"start_in_background": False},
            headers={"X-Mozunitor-Local-Token": local_tok})
        start = json.loads(body)
        check("启动项：可保存后台启动", code == 200
              and start.get("start_in_background") is False, str(start)[:120])
        code, _, body = local_client.req(
            "POST", "/api/startup", body={"autostart": True},
            headers={"X-Mozunitor-Local-Token": local_tok})
        start = json.loads(body)
        check("启动项：测试环境拒绝写自启", code == 409
              and "禁用" in str(start.get("error")), str(start)[:120])

        good = Client()
        code, _, body = good.req("POST", "/api/session/login", body={"password": PASSWORD})
        check("登录：正确口令 200", code == 200, str(code))

        # ---- 网络入口：HTTPS + TLS 指纹 + CIDR 白名单 ----
        admin = Client()
        tok = (state / "local-token").read_text(encoding="utf-8").strip()
        net_payload = {"enabled": True, "mode": "lan", "bind": "127.0.0.1",
                       "port": PORT_NET, "allowed_cidrs": ["127.0.0.0/8"]}
        code, _, body = admin.req("POST", "/api/security/network", body=net_payload,
                                  headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        check("网络：开启 HTTPS 入口", code == 200 and (d.get("network") or {}).get("enabled"),
              str(code))
        fp = (d.get("network") or {}).get("tls_fingerprint") or ""
        check("网络：返回证书指纹", len(fp) == 64)

        code, _, _ = Client(f"http://127.0.0.1:{PORT_NET}").req("GET", "/api/state")
        check("网络：明文 HTTP 访问 TLS 端口失败", code == -1, str(code))

        net = Client(f"https://127.0.0.1:{PORT_NET}", ssl._create_unverified_context())
        code, _, body = net.req("GET", "/api/setup/status")
        d = json.loads(body)
        check("网络：初始化状态可读（无桌面机器靠它判断）",
              code == 200 and d.get("needs_setup") is False, str(code))
        code, _, _ = net.req("POST", "/api/setup/complete",
                             body={"password": PASSWORD})
        check("网络：初始化完成后拒绝再次初始化", code == 409, str(code))
        code, hdr, body = net.req("POST", "/api/session/login", body={"password": PASSWORD})
        check("网络：HTTPS 登录 200", code == 200, str(code))
        check("网络：Cookie 带 Secure", "Secure" in (hdr.get("Set-Cookie") or ""))
        code, _, _ = net.req("GET", "/api/state")
        check("网络：登录后可读状态", code == 200, str(code))
        code, _, _ = net.req("GET", "/api/state", headers={"Host": "evil.example"})
        check("网络：伪造 Host 403", code == 403, str(code))

        code, _, body = admin.req("GET", "/api/security",
                                  headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        check("网络：安全页返回网络状态",
              code == 200 and (d.get("network") or {}).get("enabled"), str(code))
        cfg_saved = json.loads(cfg.read_text(encoding="utf-8"))
        check("网络：配置写回 listen.network",
              bool(cfg_saved["listen"]["network"]["enabled"]))
        check("网络：配置写回绑定地址",
              cfg_saved["listen"]["network"]["bind"] == "127.0.0.1")

        code, _, _ = admin.req("POST", "/api/security/network",
                               body={"enabled": True, "mode": "lan", "bind": "127.0.0.1",
                                     "port": PORT_NET, "allowed_cidrs": ["10.0.0.0/8"]},
                               headers={"X-Mozunitor-Local-Token": tok})
        check("网络：改白名单 200", code == 200, str(code))
        code, _, _ = net.req("GET", "/api/state")
        check("网络：白名单外来源 403", code == 403, str(code))
        admin.req("POST", "/api/security/network",
                  body={"enabled": True, "mode": "lan", "bind": "127.0.0.1",
                        "port": PORT_NET, "allowed_cidrs": ["127.0.0.0/8"]},
                  headers={"X-Mozunitor-Local-Token": tok})
        code, _, _ = net.req("GET", "/api/state")
        check("网络：恢复白名单后可读", code == 200, str(code))

        # ---- forwards：短 TTL ticket ----
        code, _, body = anon.req("POST", "/api/forward/ticket", body={"id": "panel"},
                                 headers={"X-Mozunitor-CSRF": csrf})
        d = json.loads(body)
        fticket = d.get("ticket") or ""
        furl = d.get("url") or ""
        check("转发：签发 ticket", code == 200 and fticket.startswith("mozt_"), str(code))
        check("转发：返回带 ticket 的地址", "mozu_ticket=" in furl)

        no_proxy = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        target = f"http://127.0.0.1:{PORT + 20}/?mozu_ticket={fticket}"
        with no_proxy.open(target, timeout=10) as r:
            page = r.read().decode("utf-8", "replace")
        check("转发：带 ticket 访问成功", "Mozunitor" in page)

        def _status(url: str, headers=None) -> int:
            try:
                req = urllib.request.Request(url, headers=headers or {})
                with no_proxy.open(req, timeout=10) as r:
                    return r.status
            except urllib.error.HTTPError as exc:
                return exc.code

        check("转发：无 ticket 拒绝",
              _status(f"http://127.0.0.1:{PORT + 20}/") == 401)
        check("转发：cookie 复用 ticket",
              _status(f"http://127.0.0.1:{PORT + 20}/static/app.js",
                      {"Cookie": "mozu_forward_ticket=" + fticket}) == 200)

        # ---- 1.2 账号与 mesh 路由 ----
        code, _, body = admin.req("POST", "/api/account",
                                  body={"username": "meshuser01",
                                        "password": PASSWORD},
                                  headers={"X-Mozunitor-Local-Token": tok})
        check("账号：本机管理员创建账号 200", code == 200, str(code))
        code, _, _ = net.req("POST", "/api/account",
                             body={"username": "meshuser01", "password": PASSWORD})
        check("账号：网络入口不允许创建 403", code == 403, str(code))

        acc = Client()
        code, _, body = acc.req("POST", "/api/session/login",
                                body={"username": "meshuser01",
                                      "password": PASSWORD})
        d = json.loads(body)
        check("登录：用户名+口令=管理会话",
              code == 200 and d.get("scope") == "admin", str(d)[:120])

        ro = Client()
        code, _, body = ro.req("POST", "/api/session/login",
                               body={"username": "meshuser01", "password": ""})
        d = json.loads(body)
        ro_csrf = d.get("csrf") or ""
        check("登录：仅用户名=只读会话",
              code == 200 and d.get("scope") == "read", str(d)[:120])
        code, _, _ = ro.req("GET", "/api/state")
        check("只读：可读状态", code == 200, str(code))
        code, _, _ = ro.req("POST", "/api/settings",
                            body={"section": "ui", "values": {}},
                            headers={"X-Mozunitor-CSRF": ro_csrf})
        check("只读：写请求 403", code == 403, str(code))

        bad = Client()
        code, _, _ = bad.req("POST", "/api/session/login",
                             body={"username": "meshuser01",
                                   "password": "wrong-pass-1"})
        check("登录：错口令 401", code == 401, str(code))

        code, _, body = net.req("GET", "/api/mesh/announce")
        d = json.loads(body)
        check("mesh：网络入口公告 200",
              code == 200 and (d.get("node") or {}).get("id") == "http-selftest"
              and len(d.get("tls_fp") or "") == 64, str(d)[:120])
        code, _, _ = anon.req("POST", "/api/mesh/challenge",
                              body={"node": {"id": "x", "name": "X"}})
        check("mesh：挑战只允许网络入口 403", code == 403, str(code))
        code, _, body = ro.req("GET", "/api/mesh/services")
        check("mesh：只读会话可看目录", code == 200
              and isinstance(json.loads(body).get("services"), list), str(code))
        code, _, _ = ro.req("POST", "/api/mesh/tunnel", body={"service": "panel"})
        check("mesh：只读会话开隧道 403", code == 403, str(code))
        code, _, _ = admin.req("POST", "/api/mesh/connect",
                               body={"ip": "not-an-ip", "port": 8443},
                               headers={"X-Mozunitor-Local-Token": tok})
        check("mesh：非法手动地址 400", code == 400, str(code))
        code, _, _ = admin.req("POST", "/api/mesh/forget", body={"id": "nope"},
                               headers={"X-Mozunitor-Local-Token": tok})
        check("mesh：忘记不存在的节点 404", code == 404, str(code))
        bad = Client()
        for _ in range(5):
            bad.req("POST", "/api/session/login", body={"password": "wrong"})
        code, _, _ = bad.req("POST", "/api/session/login", body={"password": "wrong"})
        check("限流：失败 5 次后 429", code == 429, str(code))

        sec = state / "security.json"
        text = sec.read_text(encoding="utf-8") if sec.exists() else ""
        check("凭据：security.json 不含明文口令", PASSWORD not in text)
        check("凭据：不存在旧 credentials.json", not (state / "credentials.json").exists())
        check("凭据：不存在旧 access-tokens.json", not (state / "access-tokens.json").exists())
        code, _, body = admin.req("POST", "/api/pair/start", body={},
                                  headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        pair_code = d.get("code") or ""
        check("配对：生成一次性码", code == 200 and len(pair_code) == 8, str(code))
        check("配对：随码给出指纹",
              (d.get("pair") or {}).get("fingerprint") == fp)

        dev = Client(f"https://127.0.0.1:{PORT_NET}", ssl._create_unverified_context())
        code, _, body = dev.req("POST", "/api/pair/complete",
                                body={"code": pair_code, "name": "手机",
                                      "fingerprint": "test-fp"})
        d = json.loads(body)
        device_token = d.get("token") or ""
        device_id = (d.get("device") or {}).get("id") or ""
        check("配对：完成并下发设备 token",
              code == 200 and device_token.startswith("mozd_"), str(code))
        code, _, _ = dev.req("GET", "/api/state",
                             headers={"Authorization": "Bearer " + device_token})
        check("配对：设备 token 可读状态", code == 200, str(code))
        code, _, _ = dev.req("GET", "/api/security",
                             headers={"Authorization": "Bearer " + device_token})
        check("配对：设备 token 进不了 admin", code == 403, str(code))
        code, _, body = admin.req("POST", "/api/devices/revoke", body={"id": device_id},
                                  headers={"X-Mozunitor-Local-Token": tok})
        check("配对：吊销设备", code == 200, str(code))
        code, _, _ = dev.req("GET", "/api/state",
                             headers={"Authorization": "Bearer " + device_token})
        check("配对：吊销后 401", code == 401, str(code))

        # ---- 节点互联：两实例配对后 mesh 读取 ----
        tmp_b = Path(tempfile.mkdtemp(prefix="mozu-b-"))
        B_HTTP, B_HTTPS = PORT + 10, PORT_NET + 10
        cfg_b = tmp_b / "services.json"
        cfg_data = json.loads(cfg.read_text(encoding="utf-8"))
        cfg_data["listen"] = {"local": {"host": "127.0.0.1", "port": B_HTTP},
                              "network": {"enabled": True, "mode": "lan",
                                          "bind": "127.0.0.1", "port": B_HTTPS,
                                          "allowed_cidrs": ["127.0.0.0/8"]}}
        cfg_data["node"] = {"id": "node-b", "name": "B"}
        cfg_b.write_text(json.dumps(cfg_data, ensure_ascii=False, indent=2),
                         encoding="utf-8")
        state_b = tmp_b / "state"
        env_b = dict(env)
        env_b.update({"MOZU_CONFIG": str(cfg_b), "MOZU_DATA_DIR": str(tmp_b),
                      "MOZU_STATE_DIR": str(state_b),
                      "MOZU_LAUNCH_TOKEN": "BLAUNCH",
                      "MOZU_ACTION_LOG": str(tmp_b / "actions.jsonl")})
        proc_b = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                                  cwd=str(ROOT), env=env_b,
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        up_b = False
        for _ in range(40):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{B_HTTP}/api/setup/status",
                                            timeout=1) as r:
                    if r.status == 200:
                        up_b = True
                        break
            except Exception:  # noqa: BLE001
                time.sleep(0.25)
        check("节点：第二实例启动", up_b)

        peer = Client(f"http://127.0.0.1:{B_HTTP}")
        code, _, _ = peer.req("POST", "/api/setup/complete",
                              body={"password": PASSWORD})
        check("节点：对端初始化", code == 200, str(code))
        btok = (state_b / "local-token").read_text(encoding="utf-8").strip()
        code, _, body = peer.req("POST", "/api/nodes/pair/start", body={},
                                 headers={"X-Mozunitor-Local-Token": btok})
        d = json.loads(body)
        bcode = d.get("code") or ""
        check("节点：对端生成配对码", code == 200 and len(bcode) == 8, str(code))

        code, _, body = admin.req("POST", "/api/nodes/pair",
                                  body={"url": f"https://127.0.0.1:{B_HTTPS}",
                                        "code": bcode},
                                  headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        check("节点：本端主动配对成功",
              code == 200 and (d.get("node") or {}).get("id") == "node-b", str(code))
        code, _, body = admin.req("GET", "/api/nodes",
                                  headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        check("节点：本端列表含对端",
              any(n.get("id") == "node-b" for n in d.get("nodes", [])))

        time.sleep(2.5)
        code, _, body = admin.req("GET", "/api/state",
                                  headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        peers = d.get("peers") or {}
        check("节点：面板拉到对端快照",
              any(str(k) == "node-b" and bool((v or {}).get("online"))
                  for k, v in peers.items()),
              str(peers)[:120])

        raw = Client(f"https://127.0.0.1:{B_HTTPS}", ssl._create_unverified_context())
        code, _, _ = raw.req("GET", "/api/node")
        check("节点：未配对访问 401", code == 401, str(code))

        code, _, body = peer.req("GET", "/api/nodes",
                                 headers={"X-Mozunitor-Local-Token": btok})
        d = json.loads(body)
        check("节点：对端列表含本端",
              any(n.get("id") == "http-selftest" for n in d.get("nodes", [])),
              str(d)[:120])

    finally:
        if proc_b is not None:
            proc_b.terminate()
            try:
                proc_b.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc_b.kill()
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
    print(f"\n=== {'全部 PASS' if not FAILS else '存在失败'}（{len(FAILS)} 项失败）===")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
