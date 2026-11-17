#!/usr/bin/env python3
"""1.2 发现 + 连接 + 添加设备窗口：双实例端到端验收。

A 开启发现并监听 UDP；测试进程直接向 A 注入 B 的公告（等价于 B 广播到 A，
同机双实例无法同时绑定同一 UDP 端口），然后走真实 UI：红点 → 窗口 → 连接 →
设备栏出现 B；同时校验 mesh 会话、服务隧道与自身公告过滤。

用法::

    python tools/mesh_discovery_selftest.py

需要 Playwright（本机 Edge）。隔离实例，端口 8341/8342/8351/8352 与 UDP 39001。
全 PASS 返回 0。
"""
from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
A_LOCAL, A_NET, A_DISC = 8341, 8342, 39001
B_LOCAL, B_NET = 8351, 8352
USER, PASSWORD = "uiuser0001", "UiPass12345"
TMP = Path(tempfile.mkdtemp(prefix="mozu-discovery-"))
FAILS: list[str] = []
PROCS: list[subprocess.Popen] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    print(f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else ""))
    if not cond:
        FAILS.append(name)
    return bool(cond)


def write_config(path: Path, node: str, local: int, net: int, *,
                 discovery: bool, expose: bool) -> None:
    svc = {
        "id": "panel", "name": "Panel", "group": "local", "tier": "core",
        "interface": {
            "version": 1,
            "lifecycle": {
                "status": {"probe": {"kind": "tcp", "host": "127.0.0.1", "port": local}},
                "start": {"unsupported": "测试实例由测试进程持有"},
                "restart": {"unsupported": "测试实例由测试进程持有"},
                "stop": {"unsupported": "测试实例由测试进程持有"},
            },
            "mesh": {"expose": expose, "target": f"127.0.0.1:{local}",
                     "port": local, "protocol": "tcp"},
        },
    }
    cfg = {
        "listen": {"local": {"host": "127.0.0.1", "port": local},
                   "network": {"enabled": True, "mode": "lan", "bind": "127.0.0.1",
                               "port": net, "allowed_cidrs": ["127.0.0.0/8"]}},
        "node": {"id": node, "name": node},
        "mesh": {"enabled": True,
                 "discovery": {"enabled": discovery, "port": A_DISC,
                               "interval_s": 60},
                 "tunnels": {"bind": "127.0.0.1"}},
        "peers": {"list": [], "discover": {"tailscale": False}},
        "forwards": {"bind": "127.0.0.1", "ports": []},
        "intervals": {"probe_local_ms": 1000, "sample_local_ms": 60000,
                      "sample_remote_ms": 60000, "peer_poll_ms": 1000,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": [svc],
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def start(name: str, cfg: Path, state: Path, *, allow_loopback: bool) -> subprocess.Popen:
    env = dict(os.environ)
    env.update({"MOZU_CONFIG": str(cfg), "MOZU_STATE_DIR": str(state),
                "MOZU_ACTION_LOG": str(state / "actions.jsonl"),
                "MOZU_NET_CATEGORY": "Private", "PYTHONIOENCODING": "utf-8"})
    if allow_loopback:
        env["MOZU_MESH_ALLOW_LOOPBACK"] = "1"
    log = (state / "server.log").open("ab")
    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env, stdout=log, stderr=log)
    PROCS.append(proc)
    return proc


def stop_all() -> None:
    for proc in PROCS:
        proc.terminate()
        try:
            proc.wait(timeout=8)
        except subprocess.TimeoutExpired:
            proc.kill()
    PROCS.clear()


def wait_up(base: str) -> None:
    for _ in range(100):
        try:
            with urllib.request.urlopen(base + "/api/setup/status", timeout=1) as r:
                if r.status == 200:
                    return
        except Exception:                              # noqa: BLE001
            time.sleep(0.2)
    raise RuntimeError(f"实例未启动：{base}")


def post(base: str, path: str, body: dict) -> int:
    req = urllib.request.Request(base + path, data=json.dumps(body).encode(),
                                 method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code


def state_of(base: str, state_dir: Path) -> dict:
    tok = (state_dir / "local-token").read_text(encoding="utf-8").strip()
    req = urllib.request.Request(base + "/api/state",
                                 headers={"X-Mozunitor-Local-Token": tok})
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.loads(r.read())


def announce(node: str, port_net: int) -> None:
    sys.path.insert(0, str(ROOT))
    from mozunitor.mesh.discovery import DiscoveryOptions, build_announce
    opts = DiscoveryOptions(node_id=node, node_name=node, version="Mozunitor/1.2.0",
                            port=port_net, tls_fp="A" * 64)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.sendto(build_announce(opts), ("127.0.0.1", A_DISC))


def wait_candidate(base: str, state_dir: Path, node: str, timeout: float = 12.0) -> dict:
    deadline = time.time() + timeout
    last: list[dict] = []
    while time.time() < deadline:
        cands = state_of(base, state_dir)["mesh"]["discovery"]["candidates"]
        last = cands
        hit = next((c for c in cands if c.get("id") == node), None)
        if hit:
            return hit
        time.sleep(0.5)
    raise AssertionError(f"没有发现 {node}：{last}")


def wait_peer(base: str, state_dir: Path, node: str, timeout: float = 15.0) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        peers = state_of(base, state_dir).get("peers") or {}
        if (peers.get(node) or {}).get("online"):
            return
        time.sleep(0.5)
    raise AssertionError(f"设备栏没有 {node}")


def main() -> int:
    a_state, b_state = TMP / "a", TMP / "b"
    a_state.mkdir(); b_state.mkdir()
    a_cfg, b_cfg = TMP / "a.json", TMP / "b.json"
    write_config(a_cfg, "node-a", A_LOCAL, A_NET, discovery=True, expose=False)
    write_config(b_cfg, "node-b", B_LOCAL, B_NET, discovery=False, expose=True)
    a_base = f"http://127.0.0.1:{A_LOCAL}"
    b_base = f"http://127.0.0.1:{B_LOCAL}"
    try:
        print("=== mesh discovery selftest (1.2) ===")
        start("a", a_cfg, a_state, allow_loopback=True)
        start("b", b_cfg, b_state, allow_loopback=False)
        wait_up(a_base); wait_up(b_base)
        check("双实例启动", True)
        for base in (a_base, b_base):
            code = post(base, "/api/setup/complete",
                        {"username": USER, "password": PASSWORD})
            check(f"初始化：{base.rsplit(':', 1)[-1]}", code == 200, str(code))

        # A 启动时会向回环发自己的公告，来源限流 2s；等窗口过去再注入 B 的公告。
        time.sleep(2.4)
        announce("node-b", B_NET)
        cand = wait_candidate(a_base, a_state, "node-b")
        check("发现：收到公告并进入候选", cand.get("port") == B_NET, str(cand)[:140])
        check("发现：来源标记为局域网", cand.get("source") == "lan", str(cand.get("source")))

        # 自身公告不得进入候选
        time.sleep(2.4)
        announce("node-a", A_NET)
        time.sleep(1.2)
        cands = state_of(a_base, a_state)["mesh"]["discovery"]["candidates"]
        check("发现：自身公告被过滤", all(c.get("id") != "node-a" for c in cands),
              str([c.get("id") for c in cands])[:100])

        with sync_playwright() as pw:
            browser = pw.chromium.launch(headless=True, channel="msedge")
            page = browser.new_page(viewport={"width": 1440, "height": 900})
            page.goto(a_base + "/")
            page.wait_for_selector("#gate:not(.hidden)", timeout=15000)
            page.fill("#gate-user", USER)
            page.fill("#gate-pass", PASSWORD)
            page.click("#gate-go")
            page.wait_for_selector("#board .svc", state="attached", timeout=20000)

            page.wait_for_selector("#board-foot .dot-badge", timeout=15000)
            check("窗口：有候选时按钮显示红点", page.is_visible("#board-foot .dot-badge"))
            page.click("#board-foot [data-add-device]")
            page.wait_for_selector("#add-device:not(.hidden)", timeout=5000)
            body = page.inner_text("#adddev-body")
            check("窗口：显示发现列表与手动添加",
                  "发现的设备" in body and "手动添加" in body, body[:80])
            check("窗口：候选行可点连接",
                  page.locator("[data-adddev-item]").count() == 1
                  and page.is_visible("[data-adddev-connect='node-b']"))
            page.screenshot(path=str(TMP / "adddevice.png"))

            page.fill("#adddev-addr", "not-an-address")
            page.click("[data-adddev-manual]")
            page.wait_for_timeout(300)
            msg = page.inner_text("#adddev-msg")
            check("窗口：非法手动地址给出提示", "格式" in msg, msg[:60])

            page.click("[data-adddev-connect='node-b']")
            page.wait_for_function(
                "() => document.querySelector('[data-adddev-item]')?.innerText"
                ".includes('已连接')", timeout=40000)
            check("连接：窗口内显示已连接", True)

            state = state_of(a_base, a_state)
            peer = next((p for p in state["mesh"]["peers"] if p.get("id") == "node-b"), {})
            check("连接：mesh 会话为控制级", peer.get("scope") == "write", str(peer)[:120])
            deadline = time.time() + 15
            tunnel = None
            while time.time() < deadline:
                state = state_of(a_base, a_state)
                tunnel = next((t for t in state["mesh"]["tunnels"]
                               if t.get("service") == "panel"
                               and t.get("state") == "listening"), None)
                if tunnel:
                    break
                time.sleep(0.5)
            check("连接：B 的 panel 出现在本机端口表",
                  bool(tunnel), str(tunnel)[:140])
            if tunnel:
                with urllib.request.urlopen(
                        f"http://127.0.0.1:{tunnel['local_port']}/", timeout=10) as r:
                    ok = r.status == 200 and b"Mozunitor" in r.read(400)
                check("连接：经本地端口访问 B 的 panel", ok)

            page.click("#adddev-close")
            wait_peer(a_base, a_state, "node-b")
            check("设备栏：连接后出现 B", True)
            page.wait_for_function(
                "() => !document.querySelector('#board-foot .dot-badge')", timeout=10000)
            check("窗口：连上后红点消失", not page.is_visible("#board-foot .dot-badge"))
            page.screenshot(path=str(TMP / "board-connected.png"))
            browser.close()
    finally:
        stop_all()
    print(f"\n=== {'全部 PASS' if not FAILS else '存在失败'}（{len(FAILS)} 项失败）===")
    print(f"截图：{TMP}")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
