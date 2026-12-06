#!/usr/bin/env python3
"""设备通道回归：hub 语义、真实 HTTP 面、假手机全链路同步、吞吐。

用法::

    python tools\\device_channel_selftest.py

覆盖：poll 投递与分片回报（乱序、坏 offset、超时、重连、排队上限、形状
与大小拒绝）、``POST /api/device/channel`` 的鉴权与体积上限（普通端点
70 KiB → 413，通道 2 MiB 放行、3 MiB → 413）、真实 ``SyncEngine`` +
``DeviceFileshareClient`` 在临时目录上的双向同步、冲突副本、设备离线后
等待与重连补齐，以及通道往返延迟与 100 MiB 折算吞吐。全 PASS 返回 0。
"""
from __future__ import annotations

import base64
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
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from mozunitor.fileshare import device_channel as dc                     # noqa: E402
from mozunitor.fileshare import protocol                                 # noqa: E402
from mozunitor.fileshare.protocol import FileshareError                  # noqa: E402
from mozunitor.fileshare.shares import ShareError, ShareStore            # noqa: E402
from mozunitor.fileshare.sync import SyncEngine, SyncStore               # noqa: E402

HTTP_PORT = 8151
NET_PORT = 8152
PASSWORD = "password123"
LIVE_DEVICE = "dev-live-1"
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


class Audit:
    """收集 hub 的审计事件；回调签名与 ``AuditLog.write`` 一致。"""

    def __init__(self) -> None:
        self.events: list[tuple[str, dict]] = []
        self._lock = threading.Lock()

    def __call__(self, event: str, **fields) -> None:
        with self._lock:
            self.events.append((str(event), dict(fields)))

    def names(self) -> list[str]:
        with self._lock:
            return [name for name, _ in self.events]

    def find(self, event: str) -> list[dict]:
        with self._lock:
            return [dict(fields) for name, fields in self.events if name == event]


def expect_channel(label: str, fn, status: int | None = None,
                   code: str | None = None) -> None:
    try:
        fn()
    except dc.ChannelError as exc:
        ok = ((status is None or exc.status == status)
              and (code is None or exc.code == code))
        check(label, ok, f"{exc.status}/{exc.code}: {exc.message}")
    except Exception as exc:                                     # noqa: BLE001
        check(label, False, f"{type(exc).__name__}: {exc}")
    else:
        check(label, False, "没有抛 ChannelError")


def _b64(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


# ---------------------------------------------------------------- hub 单测
def test_hub_shapes() -> None:
    print("[hub] 结果形状与大小校验")
    audit = Audit()
    hub = dc.DeviceChannelHub(audit=audit)
    dev = "dev-shape"
    good = {"op_id": "deadbeef", "ok": True, "offset": 0, "total": 0, "final": True}

    expect_channel("形状：result 不是对象 400",
                   lambda: hub.report(dev, "not-a-dict"), 400, "E_SHAPE")
    expect_channel("形状：op_id 不是十六进制 400",
                   lambda: hub.report(dev, {"op_id": "zz", "ok": True,
                                            "offset": 0, "total": 0, "final": True}),
                   400, "E_SHAPE")
    expect_channel("形状：ok 不是布尔 400",
                   lambda: hub.report(dev, {"op_id": "deadbeef", "ok": 1,
                                            "offset": 0, "total": 0, "final": True}),
                   400, "E_SHAPE")
    expect_channel("形状：offset 为负 400",
                   lambda: hub.report(dev, {"op_id": "deadbeef", "ok": True,
                                            "offset": -1, "total": 4, "final": True}),
                   400, "E_SHAPE")
    expect_channel("形状：既无 total 也无 final 400",
                   lambda: hub.report(dev, {"op_id": "deadbeef", "ok": True,
                                            "offset": 0}),
                   400, "E_SHAPE")
    expect_channel("形状：data 不是 base64 400",
                   lambda: hub.report(dev, {"op_id": "deadbeef", "ok": True,
                                            "data": "?!" * 8, "offset": 0,
                                            "total": 16, "final": True}),
                   400, "E_SHAPE")
    expect_channel("形状：单个分片超过 512 KiB 413",
                   lambda: hub.report(dev, {
                       "op_id": "deadbeef", "ok": True,
                       "data": _b64(b"\0" * (dc.FRAGMENT_BYTES + 10)),
                       "offset": 0, "total": dc.FRAGMENT_BYTES + 10, "final": True}),
                   413, "E_LIMIT")
    expect_channel("形状：payload 超过 512 KiB 413",
                   lambda: hub.report(dev, {
                       "op_id": "deadbeef", "ok": True,
                       "payload": {"x": "A" * (dc.MAX_PAYLOAD_BYTES + 100)},
                       "offset": 0, "total": 0, "final": True}),
                   413, "E_LIMIT")
    expect_channel("形状：失败结果缺 error 400",
                   lambda: hub.report(dev, {"op_id": "deadbeef", "ok": False,
                                            "offset": 0, "total": 0, "final": True}),
                   400, "E_SHAPE")
    expect_channel("形状：失败结果带 data 400",
                   lambda: hub.report(dev, {"op_id": "deadbeef", "ok": False,
                                            "error": {"code": "E_IO", "message": "x"},
                                            "data": _b64(b"hi"), "offset": 0,
                                            "total": 2, "final": True}),
                   400, "E_SHAPE")
    expect_channel("形状：上报未知 op 409",
                   lambda: hub.report(dev, dict(good)), 409, "E_NOOP")
    check("形状：每次拒绝都审计",
          len(audit.find("device_channel_result_reject")) >= 11,
          str(len(audit.find("device_channel_result_reject"))))


def test_hub_roundtrip() -> None:
    print("[hub] 并发投递与分片拼装")
    audit = Audit()
    hub = dc.DeviceChannelHub(audit=audit)
    dev = "dev-roundtrip"
    results: dict[str, object] = {}

    def submit(key: str, method: str, params: dict) -> None:
        try:
            results[key] = hub.submit(dev, method, params, timeout=5.0)
        except dc.ChannelError as exc:
            results[key] = exc

    ta = threading.Thread(target=submit, name="submit-read",
                          args=("a", "read", {"share": "s", "path": "a.txt",
                                              "offset": 0, "len": 8}))
    tb = threading.Thread(target=submit, name="submit-hello",
                          args=("b", "hello", {}))
    ta.start()
    tb.start()
    ops = []
    for _ in range(2):
        op = hub.poll(dev, "c1", wait_s=2.0)
        if op is not None:
            ops.append(op)
    check("并发：两条 op 同时下发", len(ops) == 2,
          str([op.method for op in ops]))
    by_method = {op.method: op for op in ops}
    check("并发：poll 返回 Op 线形状",
          all(set(op.as_wire()) == {"id", "method", "params", "ts"} for op in ops))

    hub.report(dev, {"op_id": by_method["hello"].id, "ok": True,
                     "payload": {"ok": True, "node": {"id": "phone"}},
                     "offset": 0, "total": 0, "final": True})
    tb.join(3.0)
    res_b = results.get("b")
    check("乱序：后入队的 hello 先完成",
          isinstance(res_b, dc.ChannelResult) and res_b.ok
          and (res_b.payload or {}).get("node", {}).get("id") == "phone",
          str(res_b))

    expect_channel("分片：offset 与已收字节不符 400",
                   lambda: hub.report(dev, {
                       "op_id": by_method["read"].id, "ok": True,
                       "data": _b64(b"abcd"), "offset": 2, "total": 8}),
                   400, "E_SHAPE")
    hub.report(dev, {"op_id": by_method["read"].id, "ok": True,
                     "payload": {"ok": True, "size": 8, "eof": True},
                     "data": _b64(b"abcd"), "offset": 0, "total": 8,
                     "final": False})
    time.sleep(0.1)
    check("分片：未收齐时桌面侧继续等待", "a" not in results)
    hub.report(dev, {"op_id": by_method["read"].id, "ok": True,
                     "data": _b64(b"efgh"), "offset": 4, "total": 8,
                     "final": True})
    ta.join(3.0)
    res_a = results.get("a")
    check("分片：按 offset 拼装完成",
          isinstance(res_a, dc.ChannelResult) and res_a.ok
          and res_a.data == b"abcdefgh", str(res_a))
    check("分片：payload 取首个非空分片",
          isinstance(res_a, dc.ChannelResult) and res_a.payload == {"ok": True,
                                                                   "size": 8,
                                                                   "eof": True},
          str(getattr(res_a, "payload", None)))
    check("审计：同一通道只开一次",
          audit.names().count("device_channel_open") == 1,
          str(audit.names()))

    t0 = time.monotonic()
    op = hub.poll(dev, "c1", wait_s=0.2)
    dt = time.monotonic() - t0
    check("长轮询：无 op 时按时返回空", op is None and 0.1 <= dt <= 2.0,
          f"{dt:.3f}s")

    slow = dc.DeviceChannelHub(hold_s=0.3)
    t0 = time.monotonic()
    op = slow.poll(dev, "c2", wait_s=25.0)
    dt = time.monotonic() - t0
    check("长轮询：wait 被 hold 上限夹住", op is None and dt <= 2.0, f"{dt:.3f}s")
    code, body = slow.handle_post("dev-wait", {"wait": float("nan")})
    check("长轮询：wait 非有限数 400",
          code == 400 and body.get("code") == "E_SHAPE", f"{code}/{body}")

    busy = dc.DeviceChannelHub(max_pending=1)
    tb = threading.Thread(target=lambda: busy.submit("dev-busy", "hello", {},
                                                     timeout=5.0), daemon=True)
    tb.start()
    wait_until(lambda: busy.stats("dev-busy")["queued"] == 1, 2.0)
    expect_channel("排队：超过上限 429",
                   lambda: busy.submit("dev-busy", "hello", {}, timeout=1.0),
                   429, "E_BUSY")
    op = busy.poll("dev-busy", "c3", wait_s=1.0)
    if op is not None:
        busy.report("dev-busy", {"op_id": op.id, "ok": True,
                                 "offset": 0, "total": 0, "final": True})
    tb.join(3.0)

    hub.close(dev, "c1")
    check("通道：显式 close 成功", hub.stats(dev)["opened"] is False,
          str(hub.stats(dev)))
    closes = audit.find("device_channel_close")
    check("通道：close 审计 reason=device",
          bool(closes) and closes[-1].get("reason") == "device", str(closes))
    status, body = hub.handle_post(dev, {"close": True})
    check("通道：没有打开的通道 404",
          status == 404 and body.get("code") == "E_NO_CHANNEL", f"{status} {body}")
    hub.open(dev, "c9")
    status, body = hub.handle_post(dev, {"close": True, "channel": "c8"})
    check("通道：通道号不匹配 409",
          status == 409 and body.get("code") == "E_CHANNEL_MISMATCH",
          f"{status} {body}")
    check("通道：不匹配的 close 不影响已开通道",
          hub.stats(dev)["opened"] is True, str(hub.stats(dev)))


def test_hub_timeout() -> None:
    print("[hub] 超时清理")
    audit = Audit()
    hub = dc.DeviceChannelHub(op_timeout_s=0.3, audit=audit)
    dev = "dev-timeout"
    errors: list[dc.ChannelError] = []

    def wait_op() -> None:
        try:
            hub.submit(dev, "hello", {}, timeout=5.0)
        except dc.ChannelError as exc:
            errors.append(exc)

    t = threading.Thread(target=wait_op, name="wait-timeout")
    t.start()
    check("超时：op 先入队",
          wait_until(lambda: hub.stats(dev)["queued"] == 1, 2.0),
          str(hub.stats(dev)))
    t.join(6.0)
    check("超时：未领取的 op 到期失败",
          len(errors) == 1 and errors[0].code == "E_TIMEOUT",
          str([(e.status, e.code) for e in errors]))
    check("超时：队列与在途都清空",
          hub.stats(dev)["queued"] == 0 and hub.stats(dev)["pending"] == 0,
          str(hub.stats(dev)))
    check("超时：审计 op_timeout",
          "device_channel_op_timeout" in audit.names(), str(audit.names()))

    t0 = time.monotonic()
    expect_channel("超时：桌面侧等待自带上限",
                   lambda: hub.submit("dev-timeout", "hello", {}, timeout=0.2),
                   504, "E_TIMEOUT")
    check("超时：等待不拖满 25 s", time.monotonic() - t0 < 2.0)

    # finished 表与 sweep 必须用同一时钟，否则 120 s TTL 永远不生效。
    ttl = dc.DeviceChannelHub(finished_ttl_s=0.2)
    ttl_dev = "dev-ttl"
    done: list = []
    t = threading.Thread(target=lambda: done.append(
        ttl.submit(ttl_dev, "hello", {}, timeout=5.0)), daemon=True)
    t.start()
    op = ttl.poll(ttl_dev, "c-ttl", wait_s=2.0)
    if op is not None:
        ttl.report(ttl_dev, {"op_id": op.id, "ok": True, "payload": {"ok": True},
                             "offset": 0, "total": 0, "final": True})
    t.join(3.0)
    check("清理：完成的 op 记入 finished",
          len(done) == 1 and ttl.stats(ttl_dev)["finished"] == 1,
          str(ttl.stats(ttl_dev)))
    time.sleep(0.35)
    ttl.poll(ttl_dev, "c-ttl", wait_s=0.0)          # 下一次轮询顺带清理
    check("清理：finished 超过 TTL 后被回收",
          ttl.stats(ttl_dev)["finished"] == 0, str(ttl.stats(ttl_dev)))


def test_hub_reconnect() -> None:
    print("[hub] 重连与显式关闭让旧 op 失败")
    audit = Audit()
    hub = dc.DeviceChannelHub(audit=audit)
    dev = "dev-reconnect"
    errors: list[dc.ChannelError] = []

    def wait_op() -> None:
        try:
            hub.submit(dev, "read", {"share": "s", "path": "a.txt",
                                     "offset": 0, "len": 4}, timeout=5.0)
        except dc.ChannelError as exc:
            errors.append(exc)

    t = threading.Thread(target=wait_op, name="wait-reconnect")
    t.start()
    op = hub.poll(dev, "chan-a", wait_s=2.0)
    check("重连：旧通道先领到 op", op is not None and op.method == "read")
    hub.poll(dev, "chan-b", wait_s=0.0)                 # 换通道号 = 重连
    t.join(3.0)
    check("重连：在途 op 失败 E_RECONNECT",
          len(errors) == 1 and errors[0].code == "E_RECONNECT",
          str([(e.status, e.code) for e in errors]))
    check("重连：两条审计 open", audit.names().count("device_channel_open") == 2,
          str(audit.names()))
    closes = audit.find("device_channel_close")
    check("重连：close 审计 reason=reconnect",
          bool(closes) and closes[0].get("reason") == "reconnect", str(closes))

    errors.clear()
    t = threading.Thread(target=wait_op, name="wait-close")
    t.start()
    hub.poll(dev, "chan-b", wait_s=2.0)
    status, body = hub.handle_post(dev, {"channel": "chan-b", "close": True})
    t.join(3.0)
    check("关闭：close 请求 200", status == 200 and body.get("ok") is True,
          f"{status} {body}")
    check("关闭：在途 op 失败 E_RECONNECT",
          len(errors) == 1 and errors[0].code == "E_RECONNECT",
          str([(e.status, e.code) for e in errors]))
    closes = audit.find("device_channel_close")
    check("关闭：close 审计 reason=device",
          closes[-1].get("reason") == "device", str(closes))
    status, body = hub.handle_post(dev, {"device_id": "other", "wait": 0})
    check("鉴权：handle_post 拒绝别的 device_id",
          status == 403 and body.get("code") == "E_DEVICE", f"{status} {body}")


def _respond_once(hub: dc.DeviceChannelHub, device_id: str, channel: str,
                  payload: dict, data: bytes = b"", ok: bool = True,
                  error: dict | None = None) -> dc.Op | None:
    """假手机只干一件事：领一个 op，回一片结果。"""
    op = hub.poll(device_id, channel, wait_s=3.0)
    if op is None:
        return None
    frag = {"op_id": op.id, "ok": ok, "payload": dict(payload or {}),
            "offset": 0, "total": len(data), "final": True}
    if data:
        frag["data"] = _b64(data)
    if error is not None:
        frag["error"] = error
    hub.report(device_id, frag)
    return op


def test_dsc_mapping() -> None:
    print("[client] DeviceFileshareClient 错误与数据映射")
    hub = dc.DeviceChannelHub(hold_s=1.0)
    dsc = dc.DeviceFileshareClient({"id": "dev-dsc"}, hub=hub, timeout=0.3)
    try:
        dsc.shares()
    except FileshareError as exc:
        check("client：无设备时 E_CONN", exc.code == "E_CONN", exc.code)
    else:
        check("client：无设备时 E_CONN", False, "没有抛错")

    try:
        dc.DeviceFileshareClient({})
    except ValueError:
        check("client：peer 缺 id 抛 ValueError", True)
    else:
        check("client：peer 缺 id 抛 ValueError", False)

    t = threading.Thread(target=_respond_once, args=(
        hub, "dev-dsc", "c1",
        {"ok": False, "code": "E_NOTFOUND", "error": "没有这个文件"}))
    t.start()
    try:
        dsc.stat("share-1", "缺.txt")
    except FileshareError as exc:
        check("client：mozf1 错误码透传",
              exc.code == "E_NOTFOUND" and "没有" in exc.message,
              f"{exc.code} {exc.message}")
    else:
        check("client：mozf1 错误码透传", False, "没有抛错")
    t.join(3.0)

    t = threading.Thread(target=_respond_once, args=(
        hub, "dev-dsc", "c1", {}, b"", False,
        {"code": "E_IO", "message": "boom"}))
    t.start()
    try:
        dsc.hello()
    except FileshareError as exc:
        check("client：通道级失败映射 E_IO",
              exc.code == "E_IO" and "boom" in exc.message, f"{exc.code} {exc.message}")
    else:
        check("client：通道级失败映射 E_IO", False, "没有抛错")
    t.join(3.0)

    t = threading.Thread(target=_respond_once, args=(
        hub, "dev-dsc", "c1", {"ok": True, "size": 5, "eof": True}, b"hello"))
    t.start()
    data, size, eof = dsc.read("share-1", "a.txt", 0, 5)
    check("client：read 返回 (data, size, eof)",
          data == b"hello" and size == 5 and eof is True,
          f"{data!r} {size} {eof}")
    t.join(3.0)

    t = threading.Thread(target=_respond_once, args=(
        hub, "dev-dsc", "c1", {"ok": False, "reset": True, "sig": "s2"}))
    t.start()
    page = dsc.manifest_page("share-1", "", 0, "s1", 10)
    check("client：manifest_page 不吞 reset 应答",
          page.get("reset") is True and page.get("sig") == "s2", str(page))
    t.join(3.0)

    box: dict[str, dc.Op] = {}

    def write_responder() -> None:
        op = hub.poll("dev-dsc", "c1", wait_s=3.0)
        if op is None:
            return
        box["op"] = op
        hub.report("dev-dsc", {"op_id": op.id, "ok": True,
                               "payload": {"ok": True, "offset": 3, "done": True},
                               "offset": 0, "total": 0, "final": True})

    t = threading.Thread(target=write_responder)
    t.start()
    done = dsc.write("share-1", "w.bin", 0, 3, b"abc")
    t.join(3.0)
    params = box.get("op").params if box.get("op") is not None else {}
    check("client：write 编码 data 并返回 done",
          done is True and base64.b64decode(params.get("data") or "") == b"abc"
          and params.get("total") == 3, str(params))
    check("client：close 不抛错", dsc.close() is None)


# ---------------------------------------------------------------- 真实 HTTP 面
def _build_config(path: Path) -> None:
    cfg = {
        "listen": {"host": "127.0.0.1", "port": HTTP_PORT},
        "node": {"id": "device-channel-selftest", "name": "Device-Channel-Selftest"},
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
        data = json.dumps(body).encode() if body is not None else None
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
    """只发头、不发体：服务端应在读 body 之前就给出 413。"""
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


def test_real_server(tmp: Path) -> None:
    print("[http] 真 monitor_server：鉴权、监听面、体积上限")
    cfg = tmp / "services.json"
    state = tmp / "state"
    _build_config(cfg)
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
    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    base = f"http://127.0.0.1:{HTTP_PORT}"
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
                                 body={"password": PASSWORD})
        check("初始化：设置口令", code == 200, f"{code} {body[:120]}")
        tok = (state / "local-token").read_text(encoding="utf-8").strip()
        code, _, body = anon.req("POST", "/api/security/network", body={
            "enabled": True, "mode": "lan", "bind": "127.0.0.1",
            "port": NET_PORT, "allowed_cidrs": ["127.0.0.0/8"]},
            headers={"X-Mozunitor-Local-Token": tok})
        check("网络入口：开启", code == 200, f"{code} {body[:160]}")
        code, _, body = anon.req("POST", "/api/pair/start", body={},
                                 headers={"X-Mozunitor-Local-Token": tok})
        d = json.loads(body)
        pair_code = str(d.get("code") or "")
        fingerprint = str((d.get("pair") or {}).get("fingerprint") or "")
        check("配对：拿到一次性码", code == 200 and len(pair_code) == 8,
              f"{code} {pair_code!r}")

        dev = Client(f"https://127.0.0.1:{NET_PORT}",
                     ssl._create_unverified_context())
        code, _, body = dev.req("POST", "/api/pair/complete", body={
            "code": pair_code, "name": "通道测试手机",
            "fingerprint": fingerprint or "device-channel-fp"})
        d = json.loads(body)
        token = str(d.get("token") or "")
        device_id = str((d.get("device") or {}).get("id") or "")
        check("配对：设备令牌和设备 id",
              code == 200 and token.startswith("mozd_") and bool(device_id),
              f"{code} mozd_*** len={len(token)}")
        auth = {"Authorization": "Bearer " + token}
        # 审计落 <DATA_DIR>/logs/security.jsonl（RAM 只存哈希，事件不含令牌）；
        # 先记下偏移，只断言本轮通道请求写入的尾部。
        audit_log = tmp / "logs" / "security.jsonl"
        audit_off = audit_log.stat().st_size if audit_log.is_file() else 0

        # 413 在读 body 之前就发出，客户端若还往已关闭的 socket 写体会被 RST；
        # 这里与超大请求同样只发头，避免本机回环下的发送竞态。
        status = _raw_status("/api/state", 70 * 1024, port=HTTP_PORT, tls=False)
        check("体积：普通端点 70 KiB → 413", status == 413, str(status))
        code, _, _ = dev.req("POST", "/api/device/channel",
                             body={"channel": "real-1", "wait": 0,
                                   "device_id": device_id,
                                   "pad": "y" * (1536 * 1024)}, headers=auth)
        check("体积：通道 1.5 MiB 通过（非 413）", code == 200, str(code))
        exact = 2 * 1024 * 1024
        probe = {"channel": "real-1", "wait": 0, "pad": ""}
        pad = exact - len(json.dumps(probe).encode())
        body = {"channel": "real-1", "wait": 0, "pad": "z" * pad}
        check("体积：构造的请求体恰好 2 MiB", len(json.dumps(body).encode()) == exact,
              str(len(json.dumps(body).encode())))
        code, _, _ = dev.req("POST", "/api/device/channel", body=body, headers=auth)
        check("体积：通道恰好 2 MiB 通过", code == 200, str(code))
        status = _raw_status("/api/device/channel", exact + 1, token=token)
        check("体积：通道 2 MiB + 1 字节 → 413", status == 413, str(status))
        status = _raw_status("/api/device/channel", 3 * 1024 * 1024, token=token)
        check("体积：通道 3 MiB → 413", status == 413, str(status))

        code, _, _ = dev.req("POST", "/api/device/channel",
                             body={"device_id": "other-device", "wait": 0},
                             headers=auth)
        check("鉴权：body device_id 与令牌不符 403", code == 403, str(code))
        code, _, _ = dev.req("POST", "/api/device/channel", body={
            "result": {"op_id": "deadbeef", "ok": True,
                       "offset": 0, "total": 0, "final": True}}, headers=auth)
        check("结果：未知 op 409", code == 409, str(code))
        code, _, _ = dev.req("POST", "/api/device/channel", body={
            "result": {"ok": True, "final": True}}, headers=auth)
        check("结果：形状不对 400", code == 400, str(code))
        code, _, _ = dev.req("POST", "/api/device/channel",
                             body={"close": "yes"}, headers=auth)
        check("通道：close 非布尔 400", code == 400, str(code))

        stranger = Client(f"https://127.0.0.1:{NET_PORT}",
                          ssl._create_unverified_context())
        code, _, _ = stranger.req("POST", "/api/device/channel",
                                  body={"wait": 0})
        check("鉴权：无令牌 401", code == 401, str(code))
        forged = Client(f"https://127.0.0.1:{NET_PORT}",
                        ssl._create_unverified_context())
        code, _, _ = forged.req("POST", "/api/device/channel", body={"wait": 0},
                                headers={"Authorization": "Bearer mozd_" + "0" * 48})
        check("鉴权：格式合法但未登记的 mozd_ 令牌 401/403",
              code in (401, 403), str(code))
        code, _, _ = anon.req("POST", "/api/device/channel", body={"wait": 0},
                              headers=auth)
        check("监听面：local 口拒绝通道请求 403", code == 403, str(code))

        code, _, _ = dev.req("POST", "/api/device/channel",
                             body={"close": True, "channel": "real-1"}, headers=auth)
        check("通道：close 请求 200", code == 200, str(code))
        code, _, body = dev.req("POST", "/api/device/channel",
                                body={"close": True, "channel": "real-1"}, headers=auth)
        check("通道：重复 close 404",
              code == 404 and json.loads(body).get("code") == "E_NO_CHANNEL",
              f"{code} {body[:80]}")

        text = ""
        if audit_log.is_file():
            with audit_log.open("r", encoding="utf-8") as fh:
                fh.seek(audit_off)
                text = fh.read()
        check("审计：记录通道连接", "device_channel_open" in text)
        check("审计：记录结果拒绝", "device_channel_result_reject" in text)
        close_lines = [ln for ln in text.splitlines() if "device_channel_close" in ln]
        check("审计：记录通道断开",
              any('"reason": "device"' in ln for ln in close_lines),
              close_lines[-1] if close_lines else "未找到 device_channel_close")
        leaks = [label for label, secret in
                 (("设备令牌", token), ("本地令牌", tok), ("口令", PASSWORD))
                 if secret and secret in text]
        check("审计：尾段不含令牌与口令明文",
              not leaks and "mozd_" not in text, str(leaks))

        dev.req("POST", "/api/device/channel",
                body={"channel": "real-1", "wait": 0}, headers=auth)   # 预热
        t0 = time.monotonic()
        code, _, _ = dev.req("POST", "/api/device/channel",
                             body={"channel": "real-1", "wait": 0}, headers=auth)
        dt = time.monotonic() - t0
        check("往返：真实 HTTPS 空轮询 < 200 ms", code == 200 and dt < 0.2,
              f"{dt * 1000:.1f} ms")
    finally:
        proc.terminate()
        try:
            out = proc.communicate(timeout=20)[0] or b""
        except subprocess.TimeoutExpired:
            proc.kill()
            out = proc.communicate()[0] or b""
        if FAILS:
            print("---- monitor_server 日志（尾部）----")
            print(out.decode("utf-8", "replace")[-4000:])


# ---------------------------------------------------------------- 假手机
class FakeDevice(threading.Thread):
    """临时目录上的假手机：长轮询取 op，用 mozf1 分发器执行，再分片回报。"""

    def __init__(self, base: str, device_id: str, store: ShareStore,
                 node: dict, channel: str = "phone-1"):
        super().__init__(name=f"fake-device-{channel}", daemon=True)
        self.base = base.rstrip("/")
        self.device_id = device_id
        self.store = store
        self.node = dict(node)
        self.channel = channel
        self.stop_event = threading.Event()
        self.errors: list[str] = []
        self.ops = 0
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def stop(self) -> None:
        self.stop_event.set()
        self.join(10.0)

    def post(self, payload: dict, timeout: float = 30.0) -> dict:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(self.base + "/api/device/channel", data=data,
                                     headers={"Content-Type": "application/json"})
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
                                  "message": f"fake device: {exc}"},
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
        except protocol.FileshareError as exc:
            reply, payload = {"ok": False, "code": exc.code,
                              "error": exc.message}, b""
        except ShareError as exc:
            reply, payload = {"ok": False, "code": "E_TRAVERSAL",
                              "error": str(exc)}, b""
        except Exception as exc:                                  # noqa: BLE001
            reply, payload = {"ok": False, "code": "E_IO",
                              "error": str(exc)}, b""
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


class _ChannelHTTP(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self) -> None:                              # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        try:
            payload = json.loads(raw or b"{}")
        except ValueError:
            payload = None
        status, body = self.server.hub.handle_post(          # type: ignore[attr-defined]
            self.server.device_id, payload,                  # type: ignore[attr-defined]
            client_ip=self.client_address[0])
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args) -> None:               # noqa: A003
        pass


def _serve(hub: dc.DeviceChannelHub, device_id: str) -> ThreadingHTTPServer:
    server = ThreadingHTTPServer(("127.0.0.1", 0), _ChannelHTTP)
    server.daemon_threads = True
    server.hub = hub                                         # type: ignore[attr-defined]
    server.device_id = device_id                             # type: ignore[attr-defined]
    threading.Thread(target=server.serve_forever, name="channel-http",
                     daemon=True).start()
    return server


# ---------------------------------------------------------------- 全链路同步
def test_live(tmp: Path) -> None:
    print("[live] 假手机 + 真实 SyncEngine")
    remote = tmp / "live-remote"
    local = tmp / "live-local"
    remote.mkdir()
    local.mkdir()
    (local / "本地.txt").write_text("来自桌面", encoding="utf-8")
    (remote / "远端.txt").write_text("来自手机", encoding="utf-8")
    share_store = ShareStore(tmp / "live-shares.json")
    share_id = str(share_store.add("共享", str(remote), "write")["id"])
    hub = dc.DeviceChannelHub(hold_s=1.0, op_timeout_s=20.0)
    server = _serve(hub, LIVE_DEVICE)
    base = f"http://127.0.0.1:{server.server_address[1]}"
    node = {"id": LIVE_DEVICE, "name": "手机"}
    device = FakeDevice(base, LIVE_DEVICE, share_store, node)
    device.start()
    store = SyncStore(tmp / "live-sync.json")
    engine = SyncEngine(
        state_dir=tmp / "live-state", store=store,
        client_factory=lambda row: dc.DeviceFileshareClient(row, hub=hub,
                                                           timeout=3.0),
        peers=lambda: [{"id": LIVE_DEVICE, "name": "手机", "online": True,
                        "fileshare": True}])
    task = store.add(name="手机同步", local_path=str(local), peer_id=LIVE_DEVICE,
                     share_id=share_id, peer_name="手机", share_name="共享")
    tid = str(task["id"])

    def row() -> dict:
        return next((r for r in engine.status() if r["id"] == tid), {})

    def run(timeout: float = 120.0) -> bool:
        """触发一轮并等它结束。

        ``SyncEngine.run_now`` 在上一轮线程还没退出 ``_running`` 时会静默忽略，
        而 ``last_run`` 先于线程退出写入，所以这里靠进度里的 ``running``
        确认新一轮真的开跑，没开跑就再触发一次。
        """
        before = float(row().get("last_run") or 0)
        deadline = time.monotonic() + timeout
        started = False
        while time.monotonic() < deadline:
            engine.run_now(tid)
            if wait_until(lambda: (row().get("progress") or {}).get("running")
                          or float(row().get("last_run") or 0) > before, 3.0):
                started = True
                break
            time.sleep(0.05)
        if not started:
            return False
        return wait_until(lambda: (float(row().get("last_run") or 0) > before
                                   and not (row().get("progress") or {}).get(
                                       "running")), timeout)

    def remote_write(rel: str, data: bytes) -> Path:
        target = remote / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        # 直写绕过 30 s 清单快照缓存；真实手机侧外部落盘同样有这段延迟。
        protocol._invalidate_manifest(share_id)
        return target

    try:
        check("live：首轮同步完成", run())
        check("live：桌面文件推到手机",
              wait_until(lambda: (remote / "本地.txt").is_file()
                         and (remote / "本地.txt").read_text(encoding="utf-8")
                         == "来自桌面", 20))
        check("live：手机文件拉到桌面",
              wait_until(lambda: (local / "远端.txt").is_file()
                         and (local / "远端.txt").read_text(encoding="utf-8")
                         == "来自手机", 20))

        (local / "推进.txt").write_text("推进内容", encoding="utf-8")
        check("live：增量上传完成", run())
        check("live：增量上传落盘",
              wait_until(lambda: (remote / "推进.txt").is_file()
                         and (remote / "推进.txt").read_text(encoding="utf-8")
                         == "推进内容", 20))
        remote_write("拉取.txt", "拉取内容".encode("utf-8"))
        check("live：增量下载完成", run())
        check("live：增量下载落盘",
              wait_until(lambda: (local / "拉取.txt").is_file()
                         and (local / "拉取.txt").read_text(encoding="utf-8")
                         == "拉取内容", 20))

        (local / "冲突.txt").write_text("初始内容", encoding="utf-8")
        check("live：冲突基线同步", run())
        wait_until(lambda: (remote / "冲突.txt").is_file(), 10)
        base_time = time.time() - 120
        (local / "冲突.txt").write_text("本地版本", encoding="utf-8")
        old = int(base_time * 1e9)
        os.utime(local / "冲突.txt", ns=(old, old))
        remote_write("冲突.txt", "远端版本".encode("utf-8"))
        newer = int((base_time + 60) * 1e9)
        os.utime(remote / "冲突.txt", ns=(newer, newer))
        check("live：冲突轮运行完成", run())
        copies = [p for p in local.glob("*.conflict-*") if p.is_file()]
        check("live：生成冲突副本且内容为本地版本",
              bool(copies) and all(p.read_text(encoding="utf-8") == "本地版本"
                                   for p in copies)
              and any(".conflict-手机-" in p.name for p in copies),
              str([p.name for p in copies]))
        check("live：原文件两边都是远端版本",
              (local / "冲突.txt").read_text(encoding="utf-8") == "远端版本"
              and (remote / "冲突.txt").read_text(encoding="utf-8") == "远端版本")

        device.stop()
        run()
        check("live：杀假手机后任务 waiting",
              wait_until(lambda: row().get("state") == "waiting", 40),
              str(row().get("state")))
        check("live：等待原因是通道断开",
              "连接失败" in str(row().get("waiting_reason") or ""),
              str(row().get("waiting_reason")))

        remote_write("重启后.txt", "重连补齐".encode("utf-8"))
        device2 = FakeDevice(base, LIVE_DEVICE, share_store, node,
                             channel="phone-2")
        device2.start()
        try:
            check("live：假手机以新通道重连",
                  wait_until(lambda: hub.stats(LIVE_DEVICE).get("channel")
                             == "phone-2", 15),
                  str(hub.stats(LIVE_DEVICE).get("channel")))
            check("live：重连后补齐远端新增",
                  run() and wait_until(
                      lambda: (local / "重启后.txt").is_file()
                      and (local / "重启后.txt").read_text(encoding="utf-8")
                      == "重连补齐", 60))
            check("live：补齐后回到 idle",
                  wait_until(lambda: row().get("state") == "idle", 30),
                  str(row().get("state")))

            dsc = dc.DeviceFileshareClient({"id": LIVE_DEVICE}, hub=hub,
                                           timeout=10.0)
            rtts = []
            for _ in range(20):
                t0 = time.monotonic()
                dsc.hello()
                rtts.append(time.monotonic() - t0)
            rtts.sort()
            median = rtts[len(rtts) // 2]
            check("perf：通道往返中位数 < 200 ms", median < 0.2,
                  f"{median * 1000:.1f} ms（最大 {rtts[-1] * 1000:.0f} ms）")

            size = 12 * 1024 * 1024
            big = b"\xa5" * size
            (local / "大上传.bin").write_bytes(big)
            t0 = time.monotonic()
            up_ok = run(240.0)
            up_s = time.monotonic() - t0
            target = remote / "大上传.bin"
            check("perf：12 MiB 上传落盘",
                  up_ok and target.is_file() and target.stat().st_size == size,
                  f"{up_s:.1f}s")
            up_100 = up_s * 100.0 / 12.0
            check("perf：折算 100 MiB 上传 < 600 s", up_100 < 600.0,
                  f"{up_s:.1f}s → {up_100:.0f}s")

            remote_write("大下载.bin", big)
            t0 = time.monotonic()
            down_ok = run(240.0)
            down_s = time.monotonic() - t0
            pulled = local / "大下载.bin"
            check("perf：12 MiB 下载落盘",
                  down_ok and pulled.is_file()
                  and pulled.stat().st_size == size, f"{down_s:.1f}s")
            down_100 = down_s * 100.0 / 12.0
            check("perf：折算 100 MiB 下载 < 600 s", down_100 < 600.0,
                  f"{down_s:.1f}s → {down_100:.0f}s")
            print(f"  [perf] 上传 {12.0 / max(up_s, 1e-6):.1f} MiB/s，"
                  f"下载 {12.0 / max(down_s, 1e-6):.1f} MiB/s，"
                  f"往返中位 {median * 1000:.1f} ms，"
                  f"100 MiB 折算 {up_s * 100 / 12:.0f}s / {down_s * 100 / 12:.0f}s")
            check("live：假手机没有执行错误", not device2.errors,
                  str(device2.errors[:3]))
        finally:
            device2.stop()
    finally:
        device.stop()
        server.shutdown()
        server.server_close()


def main() -> int:
    print("=== device channel selftest ===")
    tmp = Path(tempfile.mkdtemp(prefix="mozu-devchan-"))
    try:
        test_hub_shapes()
        test_hub_roundtrip()
        test_hub_timeout()
        test_hub_reconnect()
        test_dsc_mapping()
        test_real_server(tmp)
        test_live(tmp)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    if FAILS:
        print(f"\n=== {len(FAILS)} 项失败 ===")
        for name in FAILS:
            print(f"  - {name}")
        return 1
    print("\n=== 全部通过 ===")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
