#!/usr/bin/env python3
"""桌面同步端到端回归：真实 ``SyncEngine`` + ``DeviceFileshareClient`` + 假手机。

用法::

    python tools\\device_sync_selftest.py

覆盖：20 MiB 目录树双向收敛、双向增量、同路径双改的冲突副本、假手机离线后
任务 waiting 与重连补齐、传输中暂停 5 秒内停止并从断点续传，以及通道往返
延迟与 20 MiB 上传吞吐。临时目录与随机端口，不读写生产 ``.state``/``logs``。
全 PASS 返回 0。
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import random
import shutil
import sys
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from mozunitor.fileshare import device_channel as dc                     # noqa: E402
from mozunitor.fileshare import protocol                                 # noqa: E402
from mozunitor.fileshare import sync_peers                               # noqa: E402
from mozunitor.fileshare.shares import ShareError, ShareStore            # noqa: E402
from mozunitor.fileshare.sync import (CHUNK, SyncEngine, SyncStore,
                                      device_client_factory)              # noqa: E402

DEVICE_ID = "dev-sync-1"
MI = 1024 * 1024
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


# ---------------------------------------------------------------- 假手机
class FakeDevice(threading.Thread):
    """临时目录上的假手机：长轮询取 op，用 mozf1 分发器执行，再分片回报。

    ``op_delay`` 给每个 op 加固定延迟，用来把一次大文件上传拉长到可暂停的窗口。
    """

    def __init__(self, base: str, device_id: str, store: ShareStore,
                 node: dict, channel: str = "phone-1",
                 state_dir: Path | None = None):
        super().__init__(name=f"fake-device-{channel}", daemon=True)
        self.base = base.rstrip("/")
        self.device_id = device_id
        self.store = store
        self.node = dict(node)
        self.channel = channel
        self.state_dir = state_dir
        self.op_delay = 0.0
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
            if self.op_delay:
                time.sleep(self.op_delay)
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
                                                self.node, None, self.state_dir)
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
                "data": base64.b64encode(chunk).decode("ascii"),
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


# ---------------------------------------------------------------- 目录与哈希
def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            block = handle.read(MI)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def _write_file(path: Path, size: int, rnd: random.Random) -> tuple[int, str]:
    path.parent.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256()
    left = int(size)
    with open(path, "wb") as handle:
        while left:
            block = rnd.randbytes(min(left, 256 * 1024))
            handle.write(block)
            digest.update(block)
            left -= len(block)
    return int(size), digest.hexdigest()


def _hash_tree(root: Path) -> dict[str, tuple[int, str]]:
    rows: dict[str, tuple[int, str]] = {}
    for current, dirs, files in os.walk(root):
        dirs[:] = [name for name in dirs if name != protocol.SYNC_META_DIR]
        for name in files:
            if name.endswith(".mozu-part"):
                continue
            full = Path(current) / name
            try:
                stat = full.stat()
            except OSError:
                continue
            rows[full.relative_to(root).as_posix()] = (int(stat.st_size),
                                                       _sha256_file(full))
    return rows


def _make_tree(root: Path, spec: dict[str, int],
               rnd: random.Random) -> dict[str, tuple[int, str]]:
    root.mkdir(parents=True, exist_ok=True)
    expected: dict[str, tuple[int, str]] = {}
    for rel, size in spec.items():
        expected[rel] = _write_file(root / rel, size, rnd)
    return expected


# ---------------------------------------------------------------- 引擎触发
def _row(engine: SyncEngine, tid: str) -> dict:
    return next((row for row in engine.status() if row["id"] == tid), {})


def _run(engine: SyncEngine, tid: str, timeout: float = 120.0) -> bool:
    """触发一轮并等它结束；上一轮线程未退出时 run_now 会被忽略，故重试触发。"""
    before = float(_row(engine, tid).get("last_run") or 0)
    deadline = time.monotonic() + timeout
    started = False
    while time.monotonic() < deadline:
        engine.run_now(tid)
        if wait_until(lambda: ((_row(engine, tid).get("progress") or {}).get("running")
                               or float(_row(engine, tid).get("last_run") or 0) > before),
                      3.0):
            started = True
            break
        time.sleep(0.05)
    if not started:
        return False
    return wait_until(lambda: (float(_row(engine, tid).get("last_run") or 0) > before
                               and not (_row(engine, tid).get("progress") or {}).get("running")),
                      timeout)


# ---------------------------------------------------------------- 全链路
def test_sync(tmp: Path) -> None:
    print("[peers] 设备行并入与客户端分发")
    now = time.time()
    devices = [
        {"id": "dev-fresh", "name": "手机 A", "last_seen": now - 5, "revoked": False,
         "scope": "write"},
        {"id": "dev-stale", "name": "手机 B", "last_seen": now - 600, "revoked": False},
        {"id": "dev-gone", "name": "旧手机", "last_seen": now - 5, "revoked": True},
        {"id": "dev-read", "name": "只读手机", "last_seen": now - 5, "revoked": False,
         "scope": "read"},
    ]
    mesh_rows = [{"id": "mesh-1", "name": "主机", "online": True, "fileshare": True}]
    rows = sync_peers.peer_rows(mesh_rows, devices)
    dev_rows = [row for row in rows if row.get("kind") == "device"]
    check("peers：mesh 行形状不变",
          rows[0] == mesh_rows[0] and "kind" not in rows[0])
    check("peers：设备行按 last_seen 判定在线",
          [row["id"] for row in dev_rows] == ["dev-fresh", "dev-stale"]
          and dev_rows[0]["online"] and not dev_rows[1]["online"])
    check("peers：已吊销设备跳过",
          all(row["id"] != "dev-gone" for row in rows))
    check("peers：只读设备不进清单",
          "dev-read" not in {row["id"] for row in dev_rows}
          and "dev-fresh" in {row["id"] for row in dev_rows})
    called = []
    client = sync_peers.client_for_peer(dev_rows[0], lambda peer: called.append(peer))
    check("peers：设备行返回 DeviceFileshareClient",
          isinstance(client, dc.DeviceFileshareClient) and not called)
    check("peers：生产分发显式 600 s 超时", client.timeout == 600.0,
          str(client.timeout))

    print("[live] 20 MiB 目录树 + 真实 SyncEngine")
    phone = tmp / "phone"
    desktop = tmp / "desktop"
    phone.mkdir()
    desktop.mkdir()

    share_store = ShareStore(tmp / "shares.json")
    main_id = str(share_store.add("主共享", str(phone), "write")["id"])
    hub = dc.DeviceChannelHub(hold_s=1.0, op_timeout_s=30.0)
    server = _serve(hub, DEVICE_ID)
    base = f"http://127.0.0.1:{server.server_address[1]}"
    node = {"id": DEVICE_ID, "name": "手机"}
    device = FakeDevice(base, DEVICE_ID, share_store, node)
    device.start()

    state = tmp / "state"
    store = SyncStore(state / "fileshare" / "sync.json")
    engine = SyncEngine(
        state_dir=state, store=store,
        client_factory=device_client_factory(hub, timeout=10.0),
        peers=lambda: [{"id": DEVICE_ID, "name": "手机", "online": True,
                        "fileshare": True}])

    rnd = random.Random(106)
    desk_expected = _make_tree(desktop, {
        "图纸/甲.bin": 6 * MI, "图纸/乙.bin": 5 * MI,
        "文档/说明.txt": 1 * MI, "根.bin": 8 * MI}, rnd)
    phone_expected = _make_tree(phone, {
        "照片/P1.bin": 7 * MI, "照片/P2.bin": 6 * MI,
        "备份/数据.bin": 7 * MI}, rnd)
    desk_total = sum(size for size, _ in desk_expected.values())
    phone_total = sum(size for size, _ in phone_expected.values())
    check("live：两侧各 20 MiB 测试树",
          desk_total == 20 * MI and phone_total == 20 * MI,
          f"桌面 {desk_total / MI:.0f} MiB / 手机 {phone_total / MI:.0f} MiB")

    task = store.add(name="手机同步", local_path=str(desktop), peer_id=DEVICE_ID,
                     share_id=main_id, peer_name="手机", share_name="主共享")
    tid = str(task["id"])
    expected = {**desk_expected, **phone_expected}

    t0 = time.monotonic()
    first_ok = _run(engine, tid, timeout=120.0)
    first_s = time.monotonic() - t0
    check("live：20 MiB 双向首轮 2 分钟内收敛", first_ok and first_s < 120.0,
          f"{first_s:.1f}s")
    check("live：两侧哈希清单一致", _hash_tree(desktop) == _hash_tree(phone) == expected,
          f"桌面 {len(_hash_tree(desktop))} 项 / 手机 {len(_hash_tree(phone))} 项")
    stats = dict(_row(engine, tid).get("stats") or {})
    check("live：上传统计覆盖 20 MiB", int(stats.get("bytes_out") or 0) >= 20 * MI,
          f"bytes_out={int(stats.get('bytes_out') or 0) / MI:.1f} MiB")
    check("live：下载统计覆盖 20 MiB", int(stats.get("bytes_in") or 0) >= 20 * MI,
          f"bytes_in={int(stats.get('bytes_in') or 0) / MI:.1f} MiB")

    # ---- 双向增量
    (desktop / "文档/新增.txt").write_text("桌面新增", encoding="utf-8")
    (desktop / "根.bin").write_bytes(b"desktop-change" + b"\0" * 1024)
    phone_target = phone / "照片/新.jpg"
    phone_target.parent.mkdir(parents=True, exist_ok=True)
    phone_target.write_bytes(b"phone-change" + b"\1" * 2048)
    (phone / "备份/数据.bin").write_bytes(b"phone-change-2")
    protocol._invalidate_manifest(main_id)
    check("live：双向增量一轮完成", _run(engine, tid, timeout=120.0))
    changed = _hash_tree(desktop)
    check("live：两个方向的新增与修改都落盘",
          changed == _hash_tree(phone)
          and changed.get("文档/新增.txt", (0, ""))[0] == len("桌面新增".encode())
          and changed.get("照片/新.jpg", (0, ""))[0] == len(b"phone-change") + 2048
          and (desktop / "备份/数据.bin").read_bytes() == b"phone-change-2"
          and (phone / "根.bin").read_bytes().startswith(b"desktop-change"))

    # ---- 同路径双改
    (desktop / "冲突.txt").write_text("初始内容", encoding="utf-8")
    check("live：冲突基线同步完成", _run(engine, tid, timeout=120.0))
    check("live：冲突基线两侧一致",
          (phone / "冲突.txt").is_file()
          and (phone / "冲突.txt").read_text(encoding="utf-8") == "初始内容")
    base_time = time.time() - 120
    (desktop / "冲突.txt").write_text("本地版本", encoding="utf-8")
    old = int(base_time * 1e9)
    os.utime(desktop / "冲突.txt", ns=(old, old))
    phone_target = phone / "冲突.txt"
    phone_target.write_text("远端版本", encoding="utf-8")
    newer = int((base_time + 60) * 1e9)
    os.utime(phone_target, ns=(newer, newer))
    protocol._invalidate_manifest(main_id)
    check("live：冲突轮完成", _run(engine, tid, timeout=120.0))
    copies = sorted(p for p in desktop.glob("*.conflict-*") if p.is_file())
    check("live：生成冲突副本且保留本地版本",
          bool(copies) and all(p.read_text(encoding="utf-8") == "本地版本"
                               for p in copies)
          and any(".conflict-手机-" in p.name for p in copies),
          str([p.name for p in copies]))
    check("live：原文件两侧都是远端版本",
          (desktop / "冲突.txt").read_text(encoding="utf-8") == "远端版本"
          and phone_target.read_text(encoding="utf-8") == "远端版本")
    check("live：冲突副本同步到手机",
          any(p.name in {q.name for q in phone.glob("*.conflict-*")}
              for p in copies))
    check("live：冲突后再跑一轮无新副本",
          _run(engine, tid, timeout=120.0)
          and len(list(desktop.glob("*.conflict-*"))) == len(copies))

    # ---- 离线 waiting 与重连补齐
    device.stop()
    t0 = time.monotonic()
    _run(engine, tid, timeout=60.0)
    offline_s = time.monotonic() - t0
    check("live：假手机离线后进入 waiting",
          wait_until(lambda: _row(engine, tid).get("state") == "waiting", 40),
          f"{offline_s:.1f}s state={_row(engine, tid).get('state')}")
    check("live：等待原因是通道断开",
          "连接失败" in str(_row(engine, tid).get("waiting_reason") or ""),
          str(_row(engine, tid).get("waiting_reason")))
    offline_name = "离线期间.txt"
    (phone / offline_name).write_text("重连补齐", encoding="utf-8")
    protocol._invalidate_manifest(main_id)
    device2 = FakeDevice(base, DEVICE_ID, share_store, node, channel="phone-2")
    device2.start()
    try:
        check("live：假手机以新通道重连",
              wait_until(lambda: hub.stats(DEVICE_ID).get("channel") == "phone-2", 15),
              str(hub.stats(DEVICE_ID).get("channel")))
        check("live：重连后补齐离线期间新增",
              _run(engine, tid, timeout=120.0)
              and wait_until(lambda: (desktop / offline_name).is_file()
                             and (desktop / offline_name).read_text(encoding="utf-8")
                             == "重连补齐", 60))
        check("live：补齐后回到 idle",
              wait_until(lambda: _row(engine, tid).get("state") == "idle", 30),
              str(_row(engine, tid).get("state")))

        # ---- 暂停：大文件传一半后停住，继续后从断点补齐
        pause_phone = tmp / "phone-pause"
        pause_desk = tmp / "desktop-pause"
        pause_phone.mkdir()
        pause_desk.mkdir()
        pause_id = str(share_store.add("暂停共享", str(pause_phone), "write")["id"])
        big_rel = "大文件.bin"
        big_size = 48 * MI
        big_hash = _write_file(pause_desk / big_rel, big_size, random.Random(7))[1]
        pause_task = store.add(name="暂停测试", local_path=str(pause_desk),
                               peer_id=DEVICE_ID, share_id=pause_id,
                               peer_name="手机", share_name="暂停共享")
        ptid = str(pause_task["id"])
        device2.op_delay = 0.02
        engine.run_now(ptid)
        check("pause：大文件传输已开始",
              wait_until(lambda: (_row(engine, ptid).get("progress") or {}).get("running"),
                         15))
        moved = wait_until(
            lambda: int((_row(engine, ptid).get("resume") or {}).get("done") or 0)
            >= 4 * MI, 90)
        check("pause：传输推进到 4 MiB 以上", moved,
              f"resume={_row(engine, ptid).get('resume')}")
        t0 = time.monotonic()
        store.update(ptid, enabled=False)
        stopped = wait_until(
            lambda: not (_row(engine, ptid).get("progress") or {}).get("running"), 5.0)
        pause_s = time.monotonic() - t0
        check("pause：暂停后 5 秒内停止传输", stopped, f"{pause_s:.2f}s")
        part_path = pause_phone / (big_rel + ".mozu-part")
        part_size = part_path.stat().st_size if part_path.is_file() else 0
        final_path = pause_phone / big_rel
        check("pause：停在断点且未完成",
              stopped and not final_path.exists() and 4 * MI <= part_size < big_size,
              f"part={part_size / MI:.1f} MiB / {big_size / MI:.0f} MiB，"
              f"远端成品={'存在' if final_path.exists() else '不存在'}")
        paused_task = store.get(ptid) or {}
        paused_stats = dict(paused_task.get("stats") or {})
        check("pause：库里落盘 state=paused",
              paused_task.get("state") == "paused",
              str(paused_task.get("state")))
        check("pause：暂停轮已传字节落库",
              abs(int(paused_stats.get("bytes_out") or 0) - part_size) <= CHUNK,
              f"stats.bytes_out={int(paused_stats.get('bytes_out') or 0) / MI:.1f} MiB，"
              f"断点={part_size / MI:.1f} MiB")
        size_before = part_path.stat().st_size if part_path.is_file() else 0
        time.sleep(1.0)
        size_after = part_path.stat().st_size if part_path.is_file() else 0
        check("pause：停止后断点不再增长", size_after == size_before,
              f"{size_before} → {size_after}")

        engine._tick()
        time.sleep(0.3)
        check("pause：停用期间 _tick 不调度",
              not (_row(engine, ptid).get("progress") or {}).get("running"))
        device2.op_delay = 0.0
        store.update(ptid, enabled=True)
        check("pause：继续后显示状态立即离开 paused",
              _row(engine, ptid).get("state") == "idle",
              str(_row(engine, ptid).get("state")))
        check("pause：库内残留 paused 由下一轮改写",
              (store.get(ptid) or {}).get("state") == "paused",
              str((store.get(ptid) or {}).get("state")))
        store.update(ptid, last_run=time.time())    # 模拟上一轮刚结束
        last_run = float((store.get(ptid) or {}).get("last_run") or 0)
        gap = engine._task_gap(ptid)
        check("pause：继续时仍在上一轮间隔内",
              time.time() - last_run < gap,
              f"距上轮 {time.time() - last_run:.1f}s / 间隔 {gap:.1f}s")
        t0 = time.monotonic()
        engine._tick()
        started = wait_until(
            lambda: ((_row(engine, ptid).get("progress") or {}).get("running")
                     or float((store.get(ptid) or {}).get("last_run") or 0) > last_run),
            3.0)
        check("pause：_tick 门控调度续传", started)
        resumed = wait_until(
            lambda: (not (_row(engine, ptid).get("progress") or {}).get("running")
                     and float((store.get(ptid) or {}).get("last_run") or 0) > last_run
                     and (store.get(ptid) or {}).get("state") == "idle"),
            120.0)
        resume_s = time.monotonic() - t0
        check("pause：继续后补齐并校验哈希",
              resumed and final_path.is_file()
              and final_path.stat().st_size == big_size
              and _sha256_file(final_path) == big_hash,
              f"{resume_s:.1f}s")
        final_stats = dict((store.get(ptid) or {}).get("stats") or {})
        sent = (int(final_stats.get("bytes_out") or 0)
                - int(paused_stats.get("bytes_out") or 0))
        check("pause：续传只补剩余字节（按落库 stats）",
              0 < sent <= big_size - part_size + CHUNK
              and abs(sent - (big_size - part_size)) <= CHUNK,
              f"续传 {sent / MI:.1f} MiB（断点 {part_size / MI:.1f} MiB）")
        check("pause：累计字节不因暂停回退",
              abs(int(final_stats.get("bytes_out") or 0) - big_size) <= CHUNK,
              f"累计 {int(final_stats.get('bytes_out') or 0) / MI:.1f} MiB")
        check("pause：续跑后库内状态回到 idle",
              (store.get(ptid) or {}).get("state") == "idle",
              str((store.get(ptid) or {}).get("state")))

        # ---- 删除记忆：手机归档里的墓碑让桌面删掉本地残留
        tomb_state = tmp / "device-tomb-state"
        tomb_phone = tmp / "phone-tomb"
        tomb_desk = tmp / "desktop-tomb"
        tomb_phone.mkdir()
        tomb_desk.mkdir()
        tomb_share = str(share_store.add("删除记忆", str(tomb_phone), "write")["id"])
        device2.state_dir = tomb_state
        tomb_client = dc.DeviceFileshareClient({"id": DEVICE_ID}, hub=hub, timeout=10.0)
        empty = tomb_client.tombstones(tomb_share)
        check("tombstones：没有归档时返回空页而不是 E_OP",
              empty.get("entries") == [] and int(empty.get("next") or 0) == 0,
              str(empty))

        rel = "已删.txt"
        content = "被远端删除的内容".encode("utf-8")
        local = tomb_desk / rel
        local.write_bytes(content)
        old = int(time.time()) - 300
        os.utime(local, (old, old))
        archive = (tomb_state / "fileshare" / "archive" / tomb_share
                   / "2026-01-01" / rel)
        archive.parent.mkdir(parents=True, exist_ok=True)
        archive.write_bytes(content)
        at = int(time.time()) + 5
        os.utime(archive, (at, at))
        protocol._invalidate_tombstones(tomb_share)

        page = tomb_client.tombstones(tomb_share)
        rows = [row for row in page.get("entries") or [] if row.get("path") == rel]
        check("tombstones：归档条目按协议返回",
              len(rows) == 1 and int(rows[0].get("size") or 0) == len(content)
              and int(rows[0].get("at") or 0) == at,
              str(page)[:200])

        tomb_task = store.add(name="删除记忆", local_path=str(tomb_desk),
                              peer_id=DEVICE_ID, share_id=tomb_share,
                              peer_name="手机", share_name="删除记忆")
        ttid = str(tomb_task["id"])
        check("tombstones：桌面删掉本地残留",
              _run(engine, ttid, timeout=60.0)
              and wait_until(lambda: not local.exists(), 20))
        check("tombstones：远端没有因此收到上传",
              not (tomb_phone / rel).exists())

        # ---- 性能
        dsc = dc.DeviceFileshareClient({"id": DEVICE_ID}, hub=hub, timeout=10.0)
        rtts = []
        for _ in range(20):
            t0 = time.monotonic()
            dsc.hello()
            rtts.append(time.monotonic() - t0)
        rtts.sort()
        median = rtts[len(rtts) // 2]
        check("perf：通道往返中位数 < 200 ms", median < 0.2,
              f"{median * 1000:.1f} ms（最大 {rtts[-1] * 1000:.0f} ms）")

        perf_phone = tmp / "phone-perf"
        perf_desk = tmp / "desktop-perf"
        perf_phone.mkdir()
        perf_desk.mkdir()
        perf_share = str(share_store.add("吞吐共享", str(perf_phone), "write")["id"])
        perf_size = 20 * MI
        perf_hash = _write_file(perf_desk / "吞吐.bin", perf_size,
                                random.Random(106))[1]
        perf_task = store.add(name="吞吐测试", local_path=str(perf_desk),
                              peer_id=DEVICE_ID, share_id=perf_share,
                              peer_name="手机", share_name="吞吐共享")
        ptid = str(perf_task["id"])
        t0 = time.monotonic()
        perf_ok = _run(engine, ptid, timeout=240.0)
        perf_s = time.monotonic() - t0
        rate = (perf_size / MI) / max(perf_s, 1e-6)
        target = perf_phone / "吞吐.bin"
        check("perf：20 MiB 上传落盘且哈希一致",
              perf_ok and target.is_file() and target.stat().st_size == perf_size
              and _sha256_file(target) == perf_hash,
              f"{perf_s:.1f}s")
        check("perf：20 MiB 上传吞吐 ≥ 1 MiB/s", rate >= 1.0,
              f"{rate:.1f} MiB/s（{perf_s:.1f}s）")
        check("perf：折算 100 MiB 上传 < 600 s", perf_s * 5 < 600.0,
              f"{perf_s * 5:.0f}s")
        print(f"  [perf] 上传 {rate:.1f} MiB/s，往返中位 {median * 1000:.1f} ms，"
              f"100 MiB 折算 {perf_s * 5:.0f}s")
        check("live：假手机没有执行错误", not device2.errors, str(device2.errors[:3]))
    finally:
        device2.stop()
    server.shutdown()
    server.server_close()


def main() -> int:
    print("=== device sync selftest ===")
    tmp = Path(tempfile.mkdtemp(prefix="mozu-sync-"))
    try:
        test_sync(tmp)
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
