#!/usr/bin/env python3
"""1.2 前端验收：登录（控制/只读）、账号与节点、接口诊断、高级面板、无横向溢出。

用法::

    python tools/ui_mesh_check.py

需要 Playwright（本机 Edge）。隔离实例走 8361 端口，不碰真实配置。
全 PASS 返回 0。
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
PORT = 8361
USER, PASSWORD = "uiuser0001", "UiPass12345"
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    print(f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else ""))
    if not cond:
        FAILS.append(name)
    return bool(cond)


class StubHandler(BaseHTTPRequestHandler):
    def do_GET(self):                                    # noqa: N802
        body = b'{"models": ["ui-stub-model"]}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_args):
        pass


def start_stub():
    srv = ThreadingHTTPServer(("127.0.0.1", 0), StubHandler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, int(srv.server_address[1])


def build_config(path: Path, *, stub_url: str, settings_file: Path) -> None:
    adv = {
        "id": "adv", "name": "高级服务", "group": "local", "tier": "normal",
        "interface": {
            "version": 1,
            "lifecycle": {
                "status": {"probe": {"kind": "tcp", "host": "127.0.0.1", "port": PORT}},
                "start": {"unsupported": "测试持有"},
                "restart": {"unsupported": "测试持有"},
                "stop": {"unsupported": "测试持有"},
            },
            "mesh": {"expose": False},
            "advanced": {
                "panels": [{"id": "peek", "title": "模型", "kind": "http",
                            "url": stub_url, "map": "models"}],
                "settings": [{"id": "listen_port", "label": "监听端口", "type": "int",
                              "min": 1024, "max": 65535,
                              "adapter": {"kind": "json_file",
                                          "path": str(settings_file),
                                          "key": "demo.port"}}],
                "actions": [],
            },
        },
    }
    legacy = {"id": "panel", "name": "旧式服务", "group": "local", "tier": "core",
              "probe": {"kind": "tcp", "host": "127.0.0.1", "port": PORT},
              "restart": {"kind": "none"}}
    cfg = {
        "listen": {"local": {"host": "127.0.0.1", "port": PORT}},
        "node": {"id": "ui-test", "name": "UI-Test"},
        "mesh": {"enabled": False},
        "peers": {"list": [], "discover": {"tailscale": False}},
        "forwards": {"bind": "127.0.0.1", "ports": []},
        "intervals": {"probe_local_ms": 1500, "sample_local_ms": 60000,
                      "sample_remote_ms": 60000, "peer_poll_ms": 60000,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": [adv, legacy],
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def launch(pw):
    for kwargs in ({"channel": "msedge"}, {}):
        try:
            return pw.chromium.launch(headless=True, **kwargs)
        except Exception:                             # noqa: BLE001
            continue
    raise RuntimeError("没有可用的 Chromium/Edge")


def page_ready(page) -> None:
    page.wait_for_selector("#board .svc", state="attached", timeout=20000)
    heads = page.locator("#board .tier-head")
    for i in range(heads.count()):
        if heads.nth(i).get_attribute("aria-expanded") == "false":
            heads.nth(i).click()
    page.wait_for_selector("#board .svc:visible", timeout=10000)


def main() -> int:
    print("=== ui mesh check (1.2) ===")
    stub_srv, stub_port = start_stub()
    tmp = Path(tempfile.mkdtemp(prefix="mozu-ui-"))
    cfg = tmp / "services.json"
    state = tmp / "state"
    settings_file = tmp / "demo.json"
    settings_file.write_text(json.dumps({"demo": {"port": 11434}}), encoding="utf-8")
    build_config(cfg, stub_url=f"http://127.0.0.1:{stub_port}",
                 settings_file=settings_file)
    env = dict(os.environ)
    env.update({"MOZU_CONFIG": str(cfg), "MOZU_STATE_DIR": str(state),
                "MOZU_ACTION_LOG": str(tmp / "actions.jsonl"),
                "MOZU_NET_CATEGORY": "Private", "PYTHONIOENCODING": "utf-8",
                "MOZU_LAUNCH_TOKEN": "ui-launch-token-0001"})
    log = (tmp / "server.log").open("ab")
    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env, stdout=log, stderr=log)
    base = f"http://127.0.0.1:{PORT}/"
    try:
        import urllib.request
        up = False
        for _ in range(80):
            try:
                with urllib.request.urlopen(base + "api/setup/status", timeout=1) as r:
                    if r.status == 200:
                        up = True
                        break
            except Exception:                           # noqa: BLE001
                time.sleep(0.25)
        check("实例启动", up)
        with sync_playwright() as pw:
            browser = launch(pw)
            try:
                ctx = browser.new_context(viewport={"width": 1440, "height": 900})
                page = ctx.new_page()
                page.goto(base)
                page.wait_for_selector("#gate:not(.hidden)", timeout=15000)
                page.fill("#gate-user", USER)
                page.fill("#gate-pass", PASSWORD)
                if page.is_visible("#gate-pass2"):
                    page.fill("#gate-pass2", PASSWORD)
                page.click("#gate-go")
                page.wait_for_selector("#board .machine", timeout=15000)
                check("布局：本机机器块默认展开",
                      page.locator('#board .machine[data-machine="ui-test"] .tier-body:not([hidden])').count() > 0)
                page_ready(page)
                check("登录：首启用户名+口令进入面板", True)
                check("只读：控制会话无只读标记",
                      not page.is_visible("#stat-scope"))
                page.screenshot(path=str(tmp / "board-1440.png"))

                check("添加设备：入口按钮可见",
                      page.is_visible("#board-foot [data-add-device]"))
                check("添加设备：无候选时红点隐藏",
                      not page.is_visible("#board-foot .dot-badge"))
                page.click("#board-foot [data-add-device]")
                page.wait_for_selector("#add-device:not(.hidden)", timeout=5000)
                addbody = page.inner_text("#adddev-body")
                check("添加设备：窗口含发现/手动两段",
                      "发现的设备" in addbody and "手动添加" in addbody, addbody[:80])
                check("添加设备：手动地址输入可用",
                      page.is_visible("#adddev-addr"))
                page.screenshot(path=str(tmp / "adddevice.png"))
                page.click("#adddev-close")
                page.wait_for_selector("#add-device.hidden", state="attached",
                                       timeout=5000)

                page.click("#open-settings")
                page.wait_for_selector("#settings-body", timeout=10000)
                body = page.inner_text("#settings-body")
                check("设置：账号与节点段可见", "账号与节点" in body, body[:80])
                check("设置：账号已创建", "已创建" in body or "账号已存在" in body,
                      body[:120])

                page.click("#settings-close")
                page.click("#board .svc[data-sid='adv']")
                page.wait_for_selector("#side:not(.hidden)", timeout=10000)
                iface = page.inner_text("#side-iface")
                check("详情：接口诊断可见", "接口" in iface, iface[:80])
                page.wait_for_function(
                    "() => ((document.querySelector('#side-panes')||{}).innerText||'')"
                    ".includes('ui-stub-model')", timeout=15000)
                check("高级面板：http 面板渲染数据", True)
                page.set_viewport_size({"width": 1280, "height": 720})
                page.wait_for_timeout(300)
                no_overflow = page.evaluate(
                    "() => document.documentElement.scrollWidth"
                    " <= document.documentElement.clientWidth + 1")
                check("布局：1280×720 无横向溢出", no_overflow)
                page.screenshot(path=str(tmp / "board-1280.png"))
                ctx.close()

                # 壳内 launch token：自动登录；会话过期后由 authFetch 静默续期，不弹登录层
                ctx3 = browser.new_context(viewport={"width": 1440, "height": 900})
                page3 = ctx3.new_page()
                page3.goto(base + "#launch=ui-launch-token-0001")
                page3.wait_for_selector("#board .svc", state="attached", timeout=20000)
                check("壳：launch token 自动登录", not page3.is_visible("#gate"))
                page3.evaluate(
                    "() => { const s = window.__mozunitor.sessionInfo();"
                    " return fetch('/api/session/logout', {method: 'POST',"
                    " headers: {'Content-Type': 'application/json',"
                    " 'X-Mozunitor-CSRF': s.csrf}, body: '{}'}); }")
                page3.wait_for_function(
                    "async () => (await fetch('/api/session')).ok", timeout=15000)
                check("壳：会话过期后自动续期", not page3.is_visible("#gate"))
                ctx3.close()

                ctx2 = browser.new_context(viewport={"width": 1440, "height": 900})
                page2 = ctx2.new_page()
                page2.goto(base)
                page2.wait_for_selector("#gate:not(.hidden)", timeout=15000)
                page2.fill("#gate-user", USER)
                page2.click("#gate-go")
                page_ready(page2)
                check("登录：仅用户名进入只读会话",
                      page2.is_visible("#stat-scope")
                      or "只读" in page2.inner_text("body"))
                page2.click("#board-foot [data-add-device]")
                page2.wait_for_selector("#add-device:not(.hidden)", timeout=5000)
                disabled_add = page2.evaluate(
                    "() => { const b = document.querySelector('[data-adddev-manual]');"
                    " return b ? b.disabled : false; }")
                check("只读：添加设备连接按钮禁用", bool(disabled_add))
                page2.click("#adddev-close")
                page2.click("#open-settings")
                page2.wait_for_selector("#settings-body", timeout=10000)
                page2.wait_for_timeout(300)
                disabled = page2.evaluate(
                    "() => document.querySelectorAll("
                    "'#settings-body button[disabled], #settings-body .is-disabled'"
                    ").length")
                check("只读：写控件被禁用", disabled > 0, f"disabled={disabled}")
                ctx2.close()
            finally:
                browser.close()
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
        stub_srv.shutdown()
        stub_srv.server_close()
    print(f"\n=== {'全部 PASS' if not FAILS else '存在失败'}（{len(FAILS)} 项失败）===")
    print(f"截图：{tmp}")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
