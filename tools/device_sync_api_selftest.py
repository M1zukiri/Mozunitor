#!/usr/bin/env python3
"""设备作用域同步 API 回归：鉴权、归属、暂停/继续、立即同步、冲突过滤、审计。

用法::

    python tools\\device_sync_api_selftest.py

覆盖：未带令牌 401、只读设备 POST 403、他人任务 404、未知 op 400、锁冲突
409、Content-Type 415、普通端点 70 KiB → 413、local listener 拒绝、会话身份
401；pause 后 ``enabled=false`` 且 5 秒内停、resume 后重新开跑、run 触发、
冲突列表只含本设备任务，以及 ``security.jsonl`` 落 ``device_sync_*`` 事件且
不含令牌明文。全 PASS 返回 0。
"""
from __future__ import annotations

import base64
import hashlib
import http.cookiejar
import json
import os
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from mozunitor.fileshare import device_channel as dc                     # noqa: E402
from mozunitor.fileshare import protocol                                 # noqa: E402
from mozunitor.fileshare.protocol import FileshareError                  # noqa: E402
from mozunitor.fileshare.shares import ShareError, ShareStore            # noqa: E402
from mozunitor.security import account as account_mod                    # noqa: E402

HTTP_PORT = 8171
NET_PORT = 8172
PASSWORD = "password123"
ADMIN_USER = "syncadmin"
NODE_ID = "device-sync-selftest"
WRITE_ID = "dev-sync-write"
READ_ID = "dev-sync-read"
WRITE_TOKEN = "mozd_" + "1" * 48
READ_TOKEN = "mozd_" + "2" * 48
NODE_TOKEN = "mozn_" + "3" * 48
CONFLICT_NAME = "预算.conflict-测试手机-20261127-193012.md"
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    if not cond:
        FAILS.append(name)
    return bool(cond)


def wait_until(fn, timeout: float = 10.0, interval: float = 0.05) -> bool:
    end = time.time() + timeout
    while time.time() < end:
        if fn():
            return True
        time.sleep(interval)
    return bool(fn())


def _b64(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def _load(body: bytes) -> dict:
    try:
        value = json.loads(body or b"{}")
    except (ValueError, TypeError):
        return {}
    return value if isinstance(value, dict) else {}


def _text(body: bytes) -> str:
    return body.decode("utf-8", "replace") if isinstance(body, bytes) else str(body)


def _build_config(path: Path) -> None:
    cfg = {
        "listen": {"host": "127.0.0.1", "port": HTTP_PORT},
        "node": {"id": "device-sync-selftest", "name": "Device-Sync-Selftest"},
        "peers": {"list": [], "discover": {"tailscale": False}},
        "access": {"tokens_file": ".state/access-tokens.json"},
        "forwards": {"bind": "127.0.0.1", "ports": []},
        "intervals": {"probe_local_ms": 5000, "sample_local_ms": 60000,
                      "peer_poll_ms": 500,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": [{"id": "panel", "name": "面板", "group": "local",
                      "tier": "core",
                      "probe": {"kind": "tcp", "host": "127.0.0.1",
                                "port": HTTP_PORT},
                      "restart": {"kind": "none"}}],
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def _seed_devices(state: Path) -> None:
    """配对恒为 write，只读设备只能预置；令牌只落 SHA-256。"""
    state.mkdir(parents=True, exist_ok=True)
    now = time.time()
    rows = []
    for dev_id, name, scope, token in (
            (WRITE_ID, "测试手机", "write", WRITE_TOKEN),
            (READ_ID, "只读手机", "read", READ_TOKEN)):
        rows.append({
            "id": dev_id, "name": name, "fingerprint": "", "scope": scope,
            "token_hash": hashlib.sha256(token.encode("utf-8")).hexdigest(),
            "created": now, "last_seen": 0.0, "revoked": False,
        })
    (state / "devices.json").write_text(
        json.dumps({"version": 1, "devices": rows}, ensure_ascii=False, indent=2),
        encoding="utf-8")
    node = {"id": "node-sync-selftest", "name": "节点测试", "url": "",
            "fingerprint": "",
            "token_hash": hashlib.sha256(NODE_TOKEN.encode("utf-8")).hexdigest(),
            "created": now, "last_seen": 0.0}
    (state / "nodes.json").write_text(
        json.dumps({"version": 1, "nodes": [node]}, ensure_ascii=False, indent=2),
        encoding="utf-8")


def _mesh_token(client: "Client") -> str:
    """用 setup 时创建的用户名/口令走一遍 mesh 证明，换一个 mozm_ 会话令牌。"""
    code, _, body = client.req("POST", "/api/mesh/challenge", body={})
    data = _load(body)
    nonce = str(data.get("nonce") or "")
    server_id = str((data.get("node") or {}).get("id") or "")
    if code != 200 or not nonce or not server_id:
        return ""
    cid = "peer-sync-selftest"
    read_proof = account_mod.make_proof(account_mod.derive_read_key(ADMIN_USER),
                                        "read", nonce, cid, "", server_id)
    control_proof = account_mod.make_proof(account_mod.derive_control_key(PASSWORD),
                                           "control", nonce, cid, "", server_id)
    code, _, body = client.req("POST", "/api/mesh/authenticate", body={
        "node": {"id": cid, "name": "对端测试", "url": ""},
        "nonce": nonce, "read_proof": read_proof, "control_proof": control_proof})
    return str(_load(body).get("token") or "")


class Client:
    def __init__(self, base: str, ctx=None):
        self.base = base
        self.jar = http.cookiejar.CookieJar()
        handlers = [urllib.request.ProxyHandler({}),
                    urllib.request.HTTPCookieProcessor(self.jar)]
        if ctx is not None:
            handlers.insert(0, urllib.request.HTTPSHandler(context=ctx))
        self.opener = urllib.request.build_opener(*handlers)

    def req(self, method: str, path: str, *, body=None, headers=None):
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers=hdrs)
        try:
            with self.opener.open(req, timeout=20) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers), exc.read()
        except Exception as exc:                                 # noqa: BLE001
            return -1, {}, repr(exc).encode()


def _raw_status(path: str, total: int, *, token: str = "", port: int = NET_PORT,
                tls: bool = True) -> int:
    """只发头不发体：服务端应在读 body 之前给出 413。"""
    lines = [
        f"POST {path} HTTP/1.1",
        f"Host: 127.0.0.1:{port}",
        "Content-Type: application/json",
    ]
    if token:
        lines.append(f"Authorization: Bearer {token}")
    lines += [f"Content-Length: {total}", "Connection: close", "", ""]
    ctx = ssl._create_unverified_context()
    with socket.create_connection(("127.0.0.1", port), timeout=15) as raw:
        sock = ctx.wrap_socket(raw, server_hostname="127.0.0.1") if tls else raw
        with sock:
            sock.sendall("\r\n".join(lines).encode("ascii"))
            data = b""
            while b"\r\n" not in data:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                data += chunk
    if data.startswith(b"HTTP/") and len(data.split(b" ")) > 1:
        return int(data.split(b" ")[1])
    return -1


class FakePhone(threading.Thread):
    """带设备令牌的假手机：长轮询取 op，用 mozf1 分发器执行，再分片回报。"""

    def __init__(self, base: str, device_id: str, token: str, store: ShareStore,
                 node: dict, ctx, channel: str = "sync-phone"):
        super().__init__(name=f"fake-phone-{channel}", daemon=True)
        self.base = base.rstrip("/")
        self.device_id = device_id
        self.store = store
        self.node = dict(node)
        self.channel = channel
        self.auth = {"Authorization": "Bearer " + token}
        self.stop_event = threading.Event()
        self.errors: list[str] = []
        self.ops = 0
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}),
            urllib.request.HTTPSHandler(context=ctx))

    def stop(self) -> None:
        self.stop_event.set()
        self.join(10.0)

    def post(self, payload: dict, timeout: float = 30.0) -> dict:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            self.base + "/api/device/channel", data=data,
            headers={"Content-Type": "application/json", **self.auth})
        with self.opener.open(req, timeout=timeout) as resp:
            raw = resp.read()
        return dict(json.loads(raw or b"{}"))

    def run(self) -> None:
        while not self.stop_event.is_set():
            try:
                reply = self.post({"channel": self.channel, "wait": 0.2})
            except Exception:                                     # noqa: BLE001
                if self.stop_event.wait(0.1):
                    break
                continue
            op = reply.get("op")
            if not isinstance(op, dict):
                continue
            try:
                self._execute(op)
            except Exception as exc:                              # noqa: BLE001
                self.errors.append(f"{op.get('method')}: {type(exc).__name__}: {exc}")
                try:
                    self.post({"channel": self.channel, "result": {
                        "op_id": str(op.get("id") or ""), "ok": False,
                        "error": {"code": "E_IO",
                                  "message": f"fake phone: {exc}"},
                        "offset": 0, "total": 0, "final": True}})
                except Exception:                                 # noqa: BLE001
                    pass

    def _execute(self, op: dict) -> None:
        method = str(op.get("method") or "")
        params = dict(op.get("params") or {})
        body = b""
        raw = params.pop("data", None)
        if raw is not None:
            body = base64.b64decode(raw)
        req = {"v": protocol.PROTO, "op": method, **params, "_body": body}
        try:
            reply, payload = protocol._dispatch(req, self.store, self.device_id,
                                                self.node, None)
        except FileshareError as exc:
            reply, payload = {"ok": False, "code": exc.code,
                              "error": exc.message}, b""
        except ShareError as exc:
            reply, payload = {"ok": False, "code": "E_TRAVERSAL",
                              "error": str(exc)}, b""
        except Exception as exc:                                  # noqa: BLE001
            reply, payload = {"ok": False, "code": "E_IO",
                              "error": str(exc)}, b""
        if method == "write":
            # 放慢上传，保证 pause 用例能观察传输中的状态。
            time.sleep(0.12)
        self.ops += 1
        self._send_result(str(op.get("id") or ""), reply, payload)

    def _send_result(self, op_id: str, reply: dict, payload: bytes) -> None:
        total = len(payload)
        frags = [payload[i:i + dc.FRAGMENT_BYTES]
                 for i in range(0, total, dc.FRAGMENT_BYTES)] or [b""]
        for index, chunk in enumerate(frags):
            self.post({"channel": self.channel, "result": {
                "op_id": op_id, "ok": True,
                "payload": reply if index == 0 else {},
                "data": _b64(chunk),
                "offset": index * dc.FRAGMENT_BYTES,
                "total": total,
                "final": index == len(frags) - 1}})


def _run(tmp: Path) -> None:
    print("[api] 真 monitor_server + 预置设备 + 带令牌的假手机")
    state = tmp / "state"
    cfg = tmp / "services.json"
    _build_config(cfg)
    _seed_devices(state)
    env = dict(os.environ)
    env.update({
        "MOZU_CONFIG": str(cfg),
        "MOZU_DATA_DIR": str(tmp),
        "MOZU_STATE_DIR": str(state),
        "MOZU_LAUNCH_TOKEN": "TESTLAUNCH",
        "MOZU_ACTION_LOG": str(tmp / "actions.jsonl"),
        "MOZU_NET_CATEGORY": "Private",
        "MOZU_NO_ELEVATE": "1",
        "MOZU_NO_AUTOSTART": "1",
        "MOZU_FILESHARE_NO_MOUNT": "1",
        "MOZU_FILESHARE_NO_ELEVATE": "1",
        "MOZU_STARTUP_DIR": str(tmp / "startup"),
        "PYTHONIOENCODING": "utf-8",
    })
    n6_script = (
        "import json, sys\n"
        f"sys.path.insert(0, {str(ROOT)!r})\n"
        "import monitor_server as ms\n"
        "h = object.__new__(ms.Handler)\n"
        "h._auth = type('A', (), {'device_id': 'dev-sync-write'})()\n"
        "h.client_address = ('127.0.0.1', 1)\n"
        "out = []\n"
        "h._send = lambda code, body, **kw: out.append([code, body])\n"
        "ms.FILESHARE_SYNC_ENGINE = None\n"
        "h._handle_device_sync_get()\n"
        "print('RESULT' + json.dumps(out, ensure_ascii=False))\n"
    )
    n6_env = dict(env)
    n6_env["MOZU_STATE_DIR"] = str(tmp / "n6-state")
    n6_ok = False
    n6_detail = ""
    try:
        ran = subprocess.run([sys.executable, "-c", n6_script], cwd=str(ROOT),
                             env=n6_env, capture_output=True, timeout=120)
        lines = [ln for ln in ran.stdout.decode("utf-8", "replace").splitlines()
                 if ln.startswith("RESULT")]
        sent = json.loads(lines[-1][len("RESULT"):]) if lines else []
        n6_ok = bool(sent) and sent[0][0] == 400 \
            and (sent[0][1] or {}).get("error") == "同步引擎未启动"
        n6_detail = str(sent[:1]) if lines else ran.stdout.decode(
            "utf-8", "replace")[-300:]
    except Exception as exc:                                      # noqa: BLE001
        n6_detail = f"{type(exc).__name__}: {exc}"
    check("引擎未启动：GET sync → 400", n6_ok, n6_detail)

    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    base = f"http://127.0.0.1:{HTTP_PORT}"
    net_base = f"https://127.0.0.1:{NET_PORT}"
    ctx = ssl._create_unverified_context()
    phone: FakePhone | None = None
    audit_off = 0
    auth_w = {"Authorization": "Bearer " + WRITE_TOKEN}
    auth_r = {"Authorization": "Bearer " + READ_TOKEN}
    try:
        up = False
        for _ in range(80):
            try:
                with urllib.request.urlopen(base + "/api/setup/status", timeout=1) as r:
                    if r.status == 200:
                        up = True
                        break
            except Exception:                                     # noqa: BLE001
                time.sleep(0.25)
        if not check("实例启动", up):
            return

        anon = Client(base)
        code, _, body = anon.req("POST", "/api/setup/complete",
                                 body={"password": PASSWORD, "username": ADMIN_USER})
        check("初始化：设置口令", code == 200, f"{code} {body[:120]}")
        tok = ""
        for _ in range(40):
            p = state / "local-token"
            if p.is_file():
                tok = p.read_text(encoding="utf-8").strip()
                if tok:
                    break
            time.sleep(0.05)
        check("初始化：读到本机令牌", bool(tok), f"len={len(tok)}")
        code, _, body = anon.req("POST", "/api/security/network", body={
            "enabled": True, "mode": "lan", "bind": "127.0.0.1",
            "port": NET_PORT, "allowed_cidrs": ["127.0.0.0/8"]},
            headers={"X-Mozunitor-Local-Token": tok})
        check("网络入口：开启", code == 200, f"{code} {body[:160]}")

        dev = Client(net_base, ctx)
        ready = False
        for _ in range(80):
            code, _, _ = dev.req("GET", "/api/device/sync")
            if code != -1:
                ready = True
                break
            time.sleep(0.25)
        if not check("网络入口：HTTPS 就绪", ready):
            return

        code, _, body = dev.req("GET", "/api/device/sync",
                                headers={"Authorization": "Bearer " + NODE_TOKEN})
        check("鉴权：节点令牌 → 401 E_DEVICE",
              code == 401 and _load(body).get("code") == "E_DEVICE",
              f"{code} {body[:120]}")
        mesh_token = _mesh_token(dev)
        check("鉴权：铸造 mesh 会话令牌", bool(mesh_token), f"len={len(mesh_token)}")
        code, _, body = dev.req("GET", "/api/device/sync",
                                headers={"Authorization": "Bearer " + mesh_token})
        check("鉴权：mesh 令牌 → 401 E_DEVICE",
              code == 401 and _load(body).get("code") == "E_DEVICE",
              f"{code} {body[:120]}")

        remote_root = tmp / "phone-remote"
        remote_root.mkdir()
        phone_store = ShareStore(tmp / "phone-shares.json")
        share_id = str(phone_store.add("共享", str(remote_root), "write")["id"])
        phone = FakePhone(net_base, WRITE_ID, WRITE_TOKEN, phone_store,
                          {"id": WRITE_ID, "name": "测试手机"}, ctx)
        phone.start()

        local_a = tmp / "local-a"
        local_b = tmp / "local-b"
        local_d = tmp / "local-d"
        (local_a / "docs").mkdir(parents=True)
        local_b.mkdir()
        local_d.mkdir()
        (local_a / "docs" / "预算.md").write_text("预算", encoding="utf-8")
        (local_a / "docs" / CONFLICT_NAME).write_text("旧版", encoding="utf-8")
        (local_b / "其他.txt").write_text("其他", encoding="utf-8")
        (local_b / "其他.conflict-只读手机-20261127-193100.txt").write_text(
            "旧版", encoding="utf-8")
        (local_d / "run.txt").write_text("立即同步", encoding="utf-8")

        local = Client(base)
        loc_hdr = {"X-Mozunitor-Local-Token": tok}

        def add_task(name: str, directory: Path, peer_id: str, peer_name: str,
                     remote_path: str) -> str:
            code, _, body = local.req("POST", "/api/fileshare/sync", body={
                "op": "add", "name": name, "local_path": str(directory),
                "peer_id": peer_id, "peer_name": peer_name,
                "share_id": share_id, "share_name": "共享",
                "remote_path": remote_path, "mode": "both"}, headers=loc_hdr)
            data = _load(body)
            found = ""
            for row in data.get("tasks") or []:
                if isinstance(row, dict) and row.get("name") == name:
                    found = str(row.get("id") or "")
            check(f"建任务：{name}", code == 200 and bool(found),
                  f"{code} {body[:160]}")
            return found

        task_a = add_task("照片同步", local_a, WRITE_ID, "测试手机", "phone/sub")
        task_b = add_task("只读任务", local_b, READ_ID, "只读手机", "other")
        task_d = add_task("立即同步", local_d, WRITE_ID, "测试手机", "run")

        audit_log = tmp / "logs" / "security.jsonl"
        audit_off = audit_log.stat().st_size if audit_log.is_file() else 0

        def get_tasks(client: Client, headers: dict) -> tuple[int, dict, list]:
            code, _, raw = client.req("GET", "/api/device/sync", headers=headers)
            data = _load(raw)
            tasks = [t for t in data.get("tasks") or [] if isinstance(t, dict)]
            return code, data, tasks

        def get_task(task_id: str) -> dict:
            _, _, rows = get_tasks(dev, auth_w)
            for row in rows:
                if str(row.get("id") or "") == task_id:
                    return row
            return {}

        # ---- 鉴权与归属 ----
        code, _, _ = dev.req("GET", "/api/device/sync")
        check("鉴权：未带令牌 GET → 401", code == 401, str(code))
        code, _, _ = dev.req("GET", "/api/device/sync",
                             headers={"Authorization": "Bearer mozd_" + "f" * 48})
        check("鉴权：无效令牌 GET → 401", code == 401, str(code))

        code, data, rows = get_tasks(dev, auth_r)
        check("只读设备：GET 成功且 device 正确",
              code == 200 and (data.get("device") or {}).get("id") == READ_ID,
              f"{code} {data.get('device')}")
        check("只读设备：只看到自己的任务",
              [str(t.get("name")) for t in rows] == ["只读任务"],
              str([t.get("name") for t in rows]))
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "run", "id": task_b}, headers=auth_r)
        check("只读设备：POST → 403", code == 403, f"{code} {body[:120]}")

        code, data, rows = get_tasks(dev, auth_w)
        names = sorted(str(t.get("name")) for t in rows)
        check("写设备：GET 成功且 device.name 正确",
              code == 200 and (data.get("device") or {}).get("name") == "测试手机",
              f"{code} {data.get('device')}")
        check("写设备：只看到 peer_id 匹配的任务", names == ["照片同步", "立即同步"],
              str(names))

        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "pause", "id": task_b}, headers=auth_w)
        check("归属：操作他人任务 → 404",
              code == 404 and "没有这个同步任务" in _text(body),
              f"{code} {body[:120]}")
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "pause", "id": "abcdef"}, headers=auth_w)
        check("归属：任务不存在 → 404", code == 404, f"{code} {body[:120]}")
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "toggle", "id": task_a}, headers=auth_w)
        check("参数：未知 op → 400",
              code == 400 and "未知操作" in _text(body),
              f"{code} {body[:120]}")
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "pause", "id": task_a},
                                headers={**auth_w, "Content-Type": "text/plain"})
        check("参数：Content-Type 非 JSON → 415", code == 415, f"{code} {body[:120]}")
        status = _raw_status("/api/device/sync", 70 * 1024, token=WRITE_TOKEN)
        check("体积：普通端点 70 KiB → 413", status == 413, str(status))
        code, _, body = anon.req("GET", "/api/device/sync", headers=auth_w)
        check("监听面：local listener 拒绝设备端点 → 403",
              code == 403 and "网络入口" in _text(body), f"{code} {body[:120]}")

        sess = Client(net_base, ctx)
        code, _, body = sess.req("POST", "/api/session/login",
                                 body={"password": PASSWORD})
        check("会话：网络口令登录", code == 200, f"{code} {body[:120]}")
        code, _, body = sess.req("GET", "/api/device/sync")
        check("会话身份：GET → 401 E_DEVICE",
              code == 401 and _load(body).get("code") == "E_DEVICE",
              f"{code} {body[:120]}")

        # ---- 冲突口径 ----
        code, _, body = dev.req("GET", "/api/device/conflicts", headers=auth_w)
        data = _load(body)
        rows = [r for r in data.get("conflicts") or [] if isinstance(r, dict)]
        row = rows[0] if rows else {}
        check("冲突：写设备只返回本设备任务的副本",
              code == 200 and len(rows) == 1 and data.get("truncated") is False,
              f"{code} {body[:200]}")
        check("冲突：task_id / path 指向原文件",
              row.get("task_id") == task_a and row.get("path") == "docs/预算.md",
              str(row))
        check("冲突：local / remote / kept / at",
              row.get("local") == f"docs/{CONFLICT_NAME}"
              and row.get("remote") == f"phone/sub/docs/{CONFLICT_NAME}"
              and row.get("kept") == "both"
              and str(row.get("at") or "").startswith("2026-11-27T19:30:12"),
              str(row))
        code, hdrs, body = dev.req("GET", "/api/device/conflicts", headers=auth_w)
        check("限流：2 秒内二次 conflicts → 429",
              code == 429 and str(hdrs.get("Retry-After") or "").isdigit(),
              f"{code} retry={hdrs.get('Retry-After')} {body[:120]}")
        code, _, body = dev.req("GET", "/api/device/conflicts", headers=auth_r)
        rows = [r for r in _load(body).get("conflicts") or [] if isinstance(r, dict)]
        check("冲突：只读设备只看到自己任务的副本",
              code == 200 and len(rows) == 1 and rows[0].get("task_id") == task_b
              and rows[0].get("path") == "其他.txt",
              f"{code} {rows}")

        # ---- 暂停时 run 不绕开暂停 ----
        def stopped() -> bool:
            row = get_task(task_a)
            p = row.get("progress") or {}
            return row.get("state") == "paused" and not p.get("running")

        def in_transfer() -> bool:
            p = get_task(task_a).get("progress") or {}
            return bool(p.get("running")) and p.get("phase") in ("push", "pull")

        dev.req("POST", "/api/device/sync",
                body={"op": "pause", "id": task_a}, headers=auth_w)
        wait_until(stopped, timeout=10.0)
        big = local_a / "big.bin"
        chunk = os.urandom(1024 * 1024)
        with big.open("wb") as fh:
            for _ in range(8):
                fh.write(chunk)
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "run", "id": task_a}, headers=auth_w)
        check("run：暂停任务 → 400 且提示先继续",
              code == 400 and "任务已暂停" in _text(body), f"{code} {body[:120]}")
        time.sleep(2.0)
        running_now = bool((get_task(task_a).get("progress") or {}).get("running"))
        remote_big = remote_root / "phone" / "sub" / "big.bin"
        check("run：暂停任务不产生传输",
              not running_now and not remote_big.exists(),
              f"running={running_now} remote={remote_big.exists()}")

        # ---- resume 开跑、锁冲突、pause / resume ----
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "resume", "id": task_a}, headers=auth_w)
        check("resume：请求成功且 enabled=true",
              code == 200 and get_task(task_a).get("enabled") is True,
              f"{code} {body[:120]}")
        started = wait_until(in_transfer, timeout=20.0)
        check("resume：引擎进入传输中", started,
              f"{get_task(task_a).get('progress')} ops={phone.ops} "
              f"errs={phone.errors[-3:]}")
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "run", "id": task_a}, headers=auth_w)
        check("锁冲突：传输中再 run → 409",
              code == 409 and "已有操作在执行" in _text(body), f"{code} {body[:120]}")

        pause_at = time.time()
        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "pause", "id": task_a}, headers=auth_w)
        check("pause：请求成功且 enabled=false",
              code == 200 and get_task(task_a).get("enabled") is False,
              f"{code} {body[:120]}")

        halted = wait_until(stopped, timeout=5.0)
        elapsed = time.time() - pause_at
        check("pause：5 秒内停到 paused", halted and elapsed <= 5.0,
              f"elapsed={elapsed:.2f}s state={get_task(task_a).get('state')}")

        code, _, body = dev.req("POST", "/api/device/sync",
                                body={"op": "resume", "id": task_a}, headers=auth_w)
        check("resume：继续传输", code == 200 and get_task(task_a).get("enabled") is True,
              f"{code} {body[:120]}")
        resumed = wait_until(
            lambda: bool((get_task(task_a).get("progress") or {}).get("running")),
            timeout=10.0)
        check("resume：引擎重新开跑", resumed,
              str(get_task(task_a).get("progress")))

        def idle() -> bool:
            row = get_task(task_a)
            p = row.get("progress") or {}
            return row.get("state") == "idle" and not p.get("running")

        done = wait_until(idle, timeout=120.0)
        check("resume：剩余文件传完回到 idle", done,
              f"{get_task(task_a).get('state')} {get_task(task_a).get('progress')}")
        check("resume：远端 big.bin 完整（8 MiB）",
              remote_big.is_file() and remote_big.stat().st_size == 8 * 1024 * 1024,
              f"{remote_big} exists={remote_big.is_file()} "
              f"size={remote_big.stat().st_size if remote_big.is_file() else -1}")
        # 刚跑完 last_run=now，tick 有 5 秒 gap；若恰好撞上自动 tick 就等一轮再试。
        code = 0
        body = b""
        for _ in range(60):
            code, _, body = dev.req("POST", "/api/device/sync",
                                    body={"op": "run", "id": task_a}, headers=auth_w)
            if code == 200:
                break
            time.sleep(0.25)
        check("run：空闲时立即同步 → 200", code == 200, f"{code} {body[:120]}")
        dev.req("POST", "/api/device/sync",
                body={"op": "pause", "id": task_a}, headers=auth_w)
        wait_until(stopped, timeout=5.0)

        # ---- 审计 ----
        tail = b""
        if audit_log.is_file():
            with audit_log.open("rb") as fh:
                fh.seek(audit_off)
                tail = fh.read()
        text = tail.decode("utf-8", "replace")
        for event in ("device_sync_list", "device_sync_conflicts",
                      "device_sync_pause", "device_sync_resume",
                      "device_sync_run"):
            check(f"审计：{event} 落 security.jsonl",
                  f'"event": "{event}"' in text)
        check("审计：拒绝路径 device_sync_denied",
              '"event": "device_sync_denied"' in text)
        for reason in ("unauth", "bad_op", "not_found", "busy"):
            check(f"审计：拒绝原因 {reason}", f'"reason": "{reason}"' in text)
        check("审计：无设备身份的拒绝记 device=-", '"device": "-"' in text)
        list_hits = text.count('"event": "device_sync_list", "device": "dev-sync-write"')
        conflict_hits = text.count(
            '"event": "device_sync_conflicts", "device": "dev-sync-write"')
        check("审计：GET 轮询按设备只落一条", list_hits == 1 and conflict_hits == 1,
              f"list={list_hits} conflicts={conflict_hits}")
        leaks = [name for name, token in (("write", WRITE_TOKEN),
                                          ("read", READ_TOKEN),
                                          ("node", NODE_TOKEN),
                                          ("password", PASSWORD))
                 if token in text]
        check("审计：不含令牌/口令明文",
              not leaks and "mozd_" not in text and "mozn_" not in text
              and "mozm_" not in text, str(leaks))
    finally:
        if phone is not None:
            phone.stop()
        try:
            out = proc.communicate(timeout=20)[0] or b""
        except subprocess.TimeoutExpired:
            proc.kill()
            out = proc.communicate()[0] or b""
        if FAILS:
            if phone is not None and phone.errors:
                print("---- 假手机错误 ----")
                print("\n".join(phone.errors[-20:]))
            print("---- monitor_server 日志（尾部）----")
            print(out.decode("utf-8", "replace")[-4000:])


def main() -> int:
    tmp = Path(tempfile.mkdtemp(prefix="mozu-device-sync-"))
    try:
        _run(tmp)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    print()
    if FAILS:
        print(f"FAILED: {len(FAILS)} 项")
        for name in FAILS:
            print(f"  - {name}")
        return 1
    print("ALL PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
