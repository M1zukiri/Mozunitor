#!/usr/bin/env python3
"""1.3 文件共享前端验收：顶栏按钮顺序、窗口、空状态、添加/删除共享、只读禁用、无横向溢出。

用法::

    python tools/ui_fileshare_check.py

需要 Playwright（本机 Edge）。隔离实例走 8362 端口，不碰真实配置。
后端 /api/fileshare/* 未就绪时给清晰 FAIL 并继续跑 UI 部分（不抛栈）；全 PASS 返回 0。
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
PORT = 8362
USER, PASSWORD = "uifile0001", "UiPass12345"
FAILS: list[str] = []
PASSES = 0


def check(name: str, cond: bool, detail: str = "") -> bool:
    global PASSES
    print(f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else ""))
    if cond:
        PASSES += 1
    else:
        FAILS.append(name)
    return bool(cond)


def fail_group(names, reason: str) -> None:
    """一组断言因前置条件不满足而无法执行时，逐条报 FAIL 并写清原因（不抛栈）。"""
    for name in names:
        check(name, False, reason)


def build_config(path: Path) -> None:
    """最小配置：一个旧式服务占住面板，mesh 关闭，不影响文件共享窗口。"""
    svc = {"id": "panel", "name": "本机面板", "group": "local", "tier": "core",
           "probe": {"kind": "tcp", "host": "127.0.0.1", "port": PORT},
           "restart": {"kind": "none"}}
    cfg = {
        "listen": {"local": {"host": "127.0.0.1", "port": PORT}},
        "node": {"id": "ui-fileshare", "name": "UI-FileShare"},
        "mesh": {"enabled": False},
        "peers": {"list": [], "discover": {"tailscale": False}},
        "forwards": {"bind": "127.0.0.1", "ports": []},
        "intervals": {"probe_local_ms": 1500, "sample_local_ms": 60000,
                      "peer_poll_ms": 60000,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": [svc],
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def launch(pw):
    for kwargs in ({"channel": "msedge"}, {}):
        try:
            return pw.chromium.launch(headless=True, **kwargs)
        except Exception:                             # noqa: BLE001
            continue
    raise RuntimeError("没有可用的 Chromium/Edge")


def open_gate(page) -> None:
    page.wait_for_selector("#gate:not(.hidden)", timeout=15000)


def page_ready(page) -> None:
    page.wait_for_selector("#board .svc", state="attached", timeout=20000)


def login_control(page) -> None:
    """首启：用户名 + 口令 + 确认口令，进入控制会话。"""
    open_gate(page)
    page.fill("#gate-user", USER)
    page.fill("#gate-pass", PASSWORD)
    if page.is_visible("#gate-pass2"):
        page.fill("#gate-pass2", PASSWORD)
    page.click("#gate-go")
    page_ready(page)


def login_readonly(page) -> None:
    """只给用户名：只读会话。"""
    open_gate(page)
    page.fill("#gate-user", USER)
    page.click("#gate-go")
    page_ready(page)


def open_window(page) -> None:
    page.click("#fileshare-open")
    page.wait_for_selector("#fileshare:not(.hidden)", timeout=5000)
    page.wait_for_timeout(400)


def close_window(page) -> None:
    page.click("#fileshare-close")
    page.wait_for_selector("#fileshare.hidden", state="attached", timeout=5000)


def no_overflow(page) -> bool:
    return bool(page.evaluate(
        "() => document.documentElement.scrollWidth"
        " <= document.documentElement.clientWidth + 1"))


def startup_detail(log_name: str, exit_code) -> str:
    """启动失败时给出端口与日志尾巴：后端并行改造中也能一眼看出原因。"""
    tail = ""
    try:
        with open(log_name, "r", encoding="utf-8", errors="replace") as fh:
            tail = " | ".join(line.strip() for line in fh.readlines()[-3:] if line.strip())
    except OSError:
        pass
    return f"PORT={PORT} 退出码={exit_code} 日志={log_name}" + (f" 末尾：{tail}" if tail else "")


def modal_fits(page, selector: str) -> bool:
    return bool(page.evaluate(
        "sel => { const el = document.querySelector(sel); if (!el) return false;"
        " const b = el.getBoundingClientRect();"
        " return b.left >= -1 && b.right <= window.innerWidth + 1; }", selector))


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:                                 # noqa: BLE001 —— 老 Python 没有这接口
        pass
    print("=== ui fileshare check (1.3) ===")
    tmp = Path(tempfile.mkdtemp(prefix="ui-fileshare-", dir=str(ROOT / "temp")))
    cfg = tmp / "services.json"
    state = tmp / "state"
    # 共享目录放在系统临时目录：仓库内（程序目录）会被后端按安全规则拒绝共享
    share_dir = Path(tempfile.mkdtemp(prefix="mozu-fs-share-"))
    build_config(cfg)
    env = dict(os.environ)
    env.update({"MOZU_CONFIG": str(cfg), "MOZU_STATE_DIR": str(state),
                "MOZU_ACTION_LOG": str(tmp / "actions.jsonl"),
                "MOZU_NET_CATEGORY": "Private", "PYTHONIOENCODING": "utf-8",
                # 验收不碰真实盘符与真实 WebDAV 端口
                "MOZU_FILESHARE_NO_MOUNT": "1",
                "MOZU_FILESHARE_NO_ELEVATE": "1", "MOZU_NO_ELEVATE": "1",
                "MOZU_FILESHARE_WEBDAV_PORT": "38111",
                "MOZU_LAUNCH_TOKEN": "ui-fileshare-token-0001"})
    log = (tmp / "server.log").open("ab")
    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env, stdout=log, stderr=log)
    base = f"http://127.0.0.1:{PORT}/"
    backend_ready = False
    created_snap = False
    try:
        up = False
        for _ in range(80):
            try:
                with urllib.request.urlopen(base + "api/setup/status", timeout=1) as r:
                    if r.status == 200:
                        up = True
                        break
            except Exception:                         # noqa: BLE001
                time.sleep(0.25)
        if not check("实例启动", up, startup_detail(log.name, proc.poll())):
            return report(tmp)
        with sync_playwright() as pw:
            browser = launch(pw)
            try:
                ctx = browser.new_context(viewport={"width": 1440, "height": 900})
                page = ctx.new_page()
                page.goto(base)
                login_control(page)
                check("登录：首启用户名+口令进入面板", True)

                # ---- 顶栏：顺序 [时间] [文件共享] [刷新] [设置]
                check("顶栏：文件共享按钮存在",
                      page.is_visible("#fileshare-open"))
                check("顶栏：按钮文案「文件共享」",
                      "文件共享" in (page.inner_text("#fileshare-open") or ""))
                stamp = page.locator("#stamp").bounding_box()
                fs_btn = page.locator("#fileshare-open").bounding_box()
                refresh_btn = page.locator("#refresh").bounding_box()
                settings_btn = page.locator("#open-settings").bounding_box()
                check("顶栏：时间在文件共享左侧",
                      bool(stamp and fs_btn
                           and stamp["x"] + stamp["width"] <= fs_btn["x"] + 1),
                      f"stamp={stamp['x'] if stamp else None} btn={fs_btn['x'] if fs_btn else None}")
                check("顶栏：顺序 文件共享→刷新→设置",
                      bool(fs_btn and refresh_btn and settings_btn
                           and fs_btn["x"] < refresh_btn["x"] < settings_btn["x"]))
                page.screenshot(path=str(tmp / "statusbar-1440.png"))

                # ---- 后端路由是否就绪（未就绪时给清晰 FAIL，不崩溃）
                try:
                    status = page.evaluate(
                        "async () => { const r = await fetch('/api/fileshare/state');"
                        " return r.status; }")
                except Exception as exc:              # noqa: BLE001
                    status = f"error: {exc}"
                backend_ready = status == 200
                check("后端路由 /api/fileshare/state 就绪", backend_ready,
                      f"HTTP {status}" + ("" if backend_ready else "（后端并行实现中）"))

                # ---- 打开窗口
                open_window(page)
                check("窗口：打开 #fileshare", page.is_visible("#fileshare"))
                check("窗口：标题「文件共享」",
                      "文件共享" in (page.inner_text("#fileshare-title") or ""))
                body = page.inner_text("#fileshare-body")
                check("窗口：含本机共享与设备两列",
                      "本机共享" in body and "设备与共享" in body, body[:80])
                if backend_ready:
                    check("窗口：未挂载状态可见",
                          page.is_visible("#fs-mount-state")
                          and "未挂载" in page.inner_text("#fs-mount-state"))
                    check("窗口：盘符默认 Z",
                          (page.input_value("#fs-letter") or "").upper() == "Z")
                    check("空状态：还没有共享目录", "还没有共享目录" in body, body[:120])
                    check("同步：区块与空状态",
                          "同步任务" in body and "还没有同步任务" in body,
                          body[-160:])
                else:
                    check("窗口：后端未就绪时给出明确原因",
                          "不可用" in body and "fileshare" in body, body[:120])
                    check("同步：区块存在（后端未就绪时降级）",
                          "同步任务" in body, body[-120:])

                # ---- 添加共享（文本路径回退；仅后端就绪时验证落库与卡片）
                page.click("#fs-add-toggle")
                page.wait_for_selector("#fs-form:not([hidden])", timeout=5000)
                check("添加：表单展开", page.is_visible("#fs-name"))
                check("添加：归档默认 30 天",
                      page.input_value("#fs-archive-days") == "30")
                check("添加：快照默认 24 小时",
                      page.input_value("#fs-snapshot-hours") == "24")
                check("添加：快照默认保留 7 份",
                      page.input_value("#fs-snapshot-keep") == "7")
                page.fill("#fs-name", "测试共享")
                page.fill("#fs-path", str(share_dir))
                page.select_option("#fs-access", "read")
                share_resp: dict = {}

                def on_share(resp):
                    if "/api/fileshare/share" in resp.url:
                        share_resp["status"] = resp.status
                        try:
                            share_resp["body"] = resp.text()[:300]
                        except Exception:             # noqa: BLE001
                            share_resp["body"] = ""
                page.on("response", on_share)
                page.click("#fs-save")
                page.wait_for_timeout(1200)
                if backend_ready:
                    added = share_resp.get("status") == 200
                    check("添加：POST /api/fileshare/share 返回 200", added,
                          str(share_resp)[:300])
                    card = False
                    if added:
                        try:
                            page.wait_for_selector(".fs-share", timeout=15000)
                            card = True
                        except Exception:             # noqa: BLE001
                            pass
                    if not card:
                        try:
                            msg = page.inner_text("#fs-form-msg") or "（空）"
                        except Exception:             # noqa: BLE001
                            msg = "（读不到表单提示）"
                        check("添加：共享卡片出现", False, f"表单提示：{msg}")
                    else:
                        shares_text = page.inner_text("#fs-shares")
                        check("添加：共享卡片出现", "测试共享" in shares_text,
                              shares_text[:80])
                        check("添加：显示只读徽标", "只读" in shares_text)
                        path_title = page.get_attribute(".fs-share .fs-path", "title")
                        check("添加：路径 title 是全路径",
                              bool(path_title and Path(path_title) == share_dir),
                              str(path_title))
                        check("添加：归档/快照徽标",
                              "归档 30 天" in shares_text
                              and "快照 24h×7" in shares_text, shares_text[:140])
                        page.screenshot(path=str(tmp / "fileshare-added.png"))

                        # ---- 编辑共享：三个设置字段回填并改值后徽标更新
                        page.click(".fs-share [data-fs-edit]")
                        page.wait_for_selector("#fs-form:not([hidden])", timeout=5000)
                        check("编辑：表单回填归档设置",
                              page.input_value("#fs-archive-days") == "30"
                              and page.input_value("#fs-snapshot-keep") == "7")
                        page.fill("#fs-archive-days", "7")
                        page.select_option("#fs-snapshot-hours", "6")
                        page.click("#fs-save")
                        page.wait_for_timeout(1200)
                        shares_text = page.inner_text("#fs-shares")
                        check("编辑：徽标随设置更新",
                              "归档 7 天" in shares_text and "快照 6h×7" in shares_text,
                              shares_text[:140])

                        # ---- 快照：写文件 → 创建 → 面板 → 改文件/加文件 → 恢复
                        share_id = page.get_attribute(".fs-share", "data-fs-share") or ""
                        (share_dir / "a.txt").write_text("v1", encoding="utf-8")
                        snap_ready = False
                        try:
                            snap_probe = page.evaluate(
                                """async (sid) => (await fetch(
                                    '/api/fileshare/snapshot?share='
                                    + encodeURIComponent(sid))).status""", share_id)
                        except Exception as exc:          # noqa: BLE001
                            snap_probe = f"error: {exc}"
                        snap_ready = snap_probe == 200
                        check("后端路由 /api/fileshare/snapshot 就绪", snap_ready,
                              f"HTTP {snap_probe}" + ("" if snap_ready else "（后端并行实现中）"))
                        snap_checks = ["快照：POST create 返回 200", "快照：面板列出行",
                                       "快照：恢复确认层列出完整名单",
                                       "快照：extra 文件不会被删除提示",
                                       "快照：确认后恢复成功",
                                       "快照：恢复后文件内容还原",
                                       "快照：extra 文件保留",
                                       "快照：1280×720 无横向溢出"]
                        created_snap = False
                        if snap_ready:
                            snap_resp = page.evaluate(
                                """async (sid) => {
                                    const s = window.__mozunitor.sessionInfo() || {};
                                    const r = await fetch('/api/fileshare/snapshot', {
                                        method: 'POST',
                                        headers: {'Content-Type': 'application/json',
                                                  'X-Mozunitor-CSRF': s.csrf || ''},
                                        body: JSON.stringify({op: 'create', share: sid})});
                                    return {status: r.status,
                                            body: (await r.text()).slice(0, 300)};
                                }""", share_id)
                            created_snap = snap_resp.get("status") == 200
                            check("快照：POST create 返回 200", created_snap,
                                  str(snap_resp)[:300])
                        if created_snap:
                            page.click("[data-fs-snap-open]")
                            page.wait_for_selector("#fs-snap:not([hidden])", timeout=5000)
                            page.wait_for_selector(".fs-snap-row", timeout=10000)
                            snap_text = page.inner_text("#fs-snap-list")
                            check("快照：面板列出行", "文件" in snap_text,
                                  snap_text[:120])
                            page.screenshot(path=str(tmp / "fileshare-snapshot.png"))
                            # 快照之后：改一个文件（覆盖）+ 新增一个文件（extra）
                            (share_dir / "a.txt").write_text("v2", encoding="utf-8")
                            (share_dir / "new.txt").write_text("extra", encoding="utf-8")
                            snap_responses: list = []

                            def on_snap(resp):
                                if "/api/fileshare/snapshot" in resp.url:
                                    try:
                                        snap_responses.append(
                                            (resp.request.method, resp.status,
                                             resp.text()[:200]))
                                    except Exception:     # noqa: BLE001
                                        snap_responses.append(
                                            (resp.request.method, resp.status, ""))
                            page.on("response", on_snap)
                            page.on("pageerror", lambda exc: snap_responses.append(
                                ("pageerror", 0, str(exc)[:200])))
                            page.click(".fs-snap-row [data-fs-snap-restore]")
                            page.wait_for_selector(".fs-confirm", timeout=10000)
                            confirm_text = page.inner_text(".fs-confirm-box")
                            check("快照：恢复确认层列出完整名单",
                                  "覆盖" in confirm_text and "a.txt" in confirm_text
                                  and "恢复" in confirm_text, confirm_text[:200])
                            check("快照：extra 文件不会被删除提示",
                                  "快照之后新增的文件，不会被删除" in confirm_text
                                  and "new.txt" in confirm_text, confirm_text[:200])
                            page.set_viewport_size({"width": 1280, "height": 720})
                            page.wait_for_timeout(300)
                            check("快照：1280×720 无横向溢出", no_overflow(page))
                            page.screenshot(path=str(tmp / "fileshare-snapshot-1280.png"))
                            page.set_viewport_size({"width": 1440, "height": 900})
                            page.wait_for_timeout(300)
                            page.click("#fs-restore-ok")
                            page.wait_for_selector(".fs-confirm", state="detached",
                                                   timeout=15000)
                            page.wait_for_timeout(1500)
                            try:
                                snap_msg = page.inner_text("#fs-snap-msg")
                            except Exception:             # noqa: BLE001
                                snap_msg = ""
                            check("快照：确认后恢复成功",
                                  ("恢复" in snap_msg or "已恢复" in snap_msg)
                                  and "失败" not in snap_msg,
                                  f"{snap_msg[:160]} | {snap_responses[-3:]}")
                            check("快照：恢复后文件内容还原",
                                  (share_dir / "a.txt").read_text(encoding="utf-8") == "v1",
                                  f"内容={snap_responses[-3:]}")
                            check("快照：extra 文件保留", (share_dir / "new.txt").exists())
                            page.click("#fs-snap-close")
                        else:
                            fail_group(snap_checks, "快照路由未就绪或创建失败")

                    # ---- 挂载：测试环境禁用盘符操作 → 409 按普通错误展示
                    page.click("[data-fs-mount]")
                    try:
                        page.wait_for_function(
                            "() => ((document.querySelector('#fs-mount-error')||{})"
                            ".textContent||'').length > 0", timeout=10000)
                        mount_err = page.inner_text("#fs-mount-error")
                    except Exception:                 # noqa: BLE001
                        mount_err = ""
                    check("挂载：失败错误按普通错误展示（非致命）",
                          "盘符" in mount_err, mount_err[:120])
                    check("挂载：失败后按钮恢复可点",
                          page.evaluate(
                              "() => { const b = document.querySelector('[data-fs-mount]');"
                              " return !!b && !b.disabled; }"))
                else:
                    check("添加：路由未就绪，跳过落库断言", False,
                          "后端 /api/fileshare/share 未实现")
                    page.fill("#fs-name", "")
                    page.click("#fs-cancel")

                # ---- 同步任务：路由就绪 + 直接 fetch 建一条（隔离实例没有对端，后端允许先建）
                sync_ready = False
                sync_task_created = False
                try:
                    sync_probe = page.evaluate(
                        "async () => (await fetch('/api/fileshare/sync')).status")
                except Exception as exc:              # noqa: BLE001
                    sync_probe = f"error: {exc}"
                sync_ready = sync_probe in (200, 405)
                check("后端路由 /api/fileshare/sync 就绪", sync_ready,
                      f"HTTP {sync_probe}" + ("" if sync_ready else "（期望 200/405 = 路由已登记）"))
                sync_checks = ["同步：POST add 返回 200", "同步：任务行出现", "同步：模式徽标",
                               "同步：状态显示空闲或错误", "同步：本地目录 title 全路径",
                               "同步：显示对端·共享", "同步：1280×720 无横向溢出",
                               "同步：1280×720 窗口不越界"]
                if backend_ready and sync_ready:
                    payload = {
                        "op": "add", "name": "UI 同步", "local_path": str(share_dir),
                        "peer_id": "ui-peer", "peer_name": "UI-Peer",
                        "share_id": "ui-share", "share_name": "文档", "mode": "both",
                    }
                    created = page.evaluate(
                        """async (payload) => {
                            const s = window.__mozunitor.sessionInfo() || {};
                            const r = await fetch('/api/fileshare/sync', {
                                method: 'POST',
                                headers: {'Content-Type': 'application/json',
                                          'X-Mozunitor-CSRF': s.csrf || ''},
                                body: JSON.stringify(payload)});
                            return {status: r.status, body: (await r.text()).slice(0, 300)};
                        }""", payload)
                    ok_create = created.get("status") == 200
                    check("同步：POST add 返回 200", ok_create, str(created)[:300])
                    if ok_create:
                        try:
                            page.wait_for_selector(".fs-task", timeout=15000)
                            sync_task_created = True
                        except Exception:             # noqa: BLE001
                            pass
                    if sync_task_created:
                        sync_text = page.inner_text("#fs-sync-list")
                        check("同步：任务行出现", "UI 同步" in sync_text, sync_text[:120])
                        check("同步：模式徽标", "双向" in sync_text)
                        sync_states = ("空闲", "错误", "等待对端", "重试中",
                                       "传输中", "扫描中", "已暂停")
                        check("同步：状态显示具体状态",
                              any(s in sync_text for s in sync_states),
                              sync_text[:160])
                        task_state = page.get_attribute(".fs-task", "data-state") or ""
                        check("同步：data-state 为契约枚举值",
                              task_state in ("idle", "error", "waiting", "retrying",
                                             "transferring", "scanning", "paused"),
                              f"data-state={task_state}")
                        check("同步：等待态显示原因与重试倒计时",
                              "等待对端" not in sync_text
                              or ("下次重试" in sync_text
                                  and ("即将重试" in sync_text
                                       or ":" in sync_text)), sync_text[:160])
                        sync_title = page.get_attribute(".fs-task .fs-path", "title")
                        check("同步：本地目录 title 全路径",
                              bool(sync_title and Path(sync_title) == share_dir),
                              str(sync_title))
                        check("同步：显示对端·共享",
                              "UI-Peer" in sync_text and "文档" in sync_text)
                        page.screenshot(path=str(tmp / "fileshare-sync.png"))
                        page.set_viewport_size({"width": 1280, "height": 720})
                        page.wait_for_timeout(300)
                        check("同步：1280×720 无横向溢出", no_overflow(page))
                        check("同步：1280×720 窗口不越界",
                              modal_fits(page, "#fileshare .modal-box"))
                        page.screenshot(path=str(tmp / "fileshare-sync-1280.png"))
                        page.set_viewport_size({"width": 1440, "height": 900})
                        page.wait_for_timeout(300)
                    else:
                        fail_group(sync_checks[1:],
                                   "创建后 15s 内列表没有出现任务行（可看 fileshare-sync.png）")
                else:
                    fail_group(sync_checks,
                               f"前置未就绪：state={backend_ready} sync路由={sync_ready}")

                # ---- 布局：两种分辨率无横向溢出，窗口不越界
                for width, height, shot in ((1440, 900, "fileshare-1440.png"),
                                            (1280, 720, "fileshare-1280.png")):
                    page.set_viewport_size({"width": width, "height": height})
                    page.wait_for_timeout(300)
                    check(f"布局：{width}×{height} 无横向溢出", no_overflow(page))
                    check(f"布局：{width}×{height} 窗口不越界",
                          modal_fits(page, "#fileshare .modal-box"))
                    page.screenshot(path=str(tmp / shot))
                close_window(page)
                check("窗口：关闭后隐藏", not page.is_visible("#fileshare"))

                # ---- 冲突副本视图：列出 + 文本差异
                (share_dir / "conflict-demo.txt").write_text("current\n", encoding="utf-8")
                (share_dir / "conflict-demo.conflict-node-a-20260101-000000.txt").write_text(
                    "old\n", encoding="utf-8")
                page.click("#fileshare-open")
                page.wait_for_selector("#fs-conflicts-open", timeout=8000)
                page.click("#fs-conflicts-open")
                page.wait_for_selector("#fs-conflict-list .fs-conflict-row", timeout=20000)
                conflict_text = page.inner_text("#fs-conflict-list")
                check("冲突：列表含冲突副本",
                      "conflict-demo.conflict-node-a-20260101-000000.txt" in conflict_text,
                      conflict_text[:140])
                page.locator("#fs-conflict-list .fs-conflict-row").first.click()
                page.wait_for_selector("#fs-conflict-detail .fs-diff", timeout=10000)
                diff_text = page.inner_text("#fs-conflict-detail .fs-diff")
                check("冲突：差异含当前与旧内容",
                      "current" in diff_text and "old" in diff_text, diff_text[:160])
                check("冲突：行内处置按钮",
                      page.locator('#fs-conflict-detail [data-fs-conflict-act="use_copy"]').is_visible()
                      and page.locator('#fs-conflict-detail [data-fs-conflict-act="keep_current"]').is_visible())
                page.screenshot(path=str(tmp / "fileshare-conflicts.png"))
                page.click("#fs-conflicts-close")
                close_window(page)

                # ---- 设置页：文件共享上限与提权入口
                page.click("#open-settings")
                page.wait_for_selector("#fs-limit-value", timeout=8000)
                settings_title = page.inner_text("#settings-title")
                check("设置：标题带版本号", "Mozunitor/" in settings_title, settings_title)
                limit_text = page.inner_text("#fs-limit-value")
                check("设置：显示单文件上限", "MB" in limit_text, limit_text)
                check("设置：有解锁按钮", page.is_visible("[data-fs-unlock]"))
                check("设置：有提权区", page.is_visible("#elevation-body"))
                check("设置：有启动时提权开关",
                      page.is_visible("input[data-elevate-start]"))
                check("设置：有提权按钮", page.is_visible("[data-elevate-now]"))
                unlock_btn = page.locator("[data-fs-unlock]")
                if unlock_btn.is_disabled():
                    check("设置：上限已解锁时按钮禁用并标注",
                          "解锁" in unlock_btn.inner_text(), unlock_btn.inner_text())
                else:
                    unlock_btn.click()
                    page.wait_for_timeout(800)
                    msg_text = page.inner_text("#fs-limit-msg")
                    check("设置：提权入口在测试环境被拒并提示",
                          "禁用" in msg_text or "失败" in msg_text, msg_text[:80])
                page.screenshot(path=str(tmp / "settings-fileshare.png"))
                page.click("#settings-close")
                ctx.close()

                # ---- 只读会话：写操作禁用
                ctx_ro = browser.new_context(viewport={"width": 1440, "height": 900})
                page_ro = ctx_ro.new_page()
                page_ro.goto(base)
                login_readonly(page_ro)
                check("只读：顶栏只读标记可见", page_ro.is_visible("#stat-scope"))
                open_window(page_ro)
                ro_body = page_ro.inner_text("#fileshare-body")
                check("只读：窗口提示禁用原因",
                      "只读" in ro_body and "禁用" in ro_body, ro_body[:80])
                add_disabled = page_ro.evaluate(
                    "() => { const b = document.querySelector('#fs-add-toggle');"
                    " return b ? b.disabled : false; }")
                save_disabled = page_ro.evaluate(
                    "() => { const b = document.querySelector('#fs-save');"
                    " return b ? b.disabled : false; }")
                check("只读：添加共享按钮禁用", bool(add_disabled))
                check("只读：保存按钮禁用", bool(save_disabled))
                edit_disabled = page_ro.evaluate(
                    "() => { const b = document.querySelector('[data-fs-edit]');"
                    " return b ? b.disabled : false; }")
                check("只读：共享编辑按钮禁用", bool(edit_disabled))
                if created_snap:
                    try:
                        page_ro.click("[data-fs-snap-open]")
                        page_ro.wait_for_selector("#fs-snap:not([hidden])", timeout=5000)
                        page_ro.wait_for_selector(".fs-snap-row", timeout=10000)
                        ro_create = page_ro.evaluate(
                            "() => { const b = document.querySelector('#fs-snap-create');"
                            " return b ? b.disabled : false; }")
                        ro_restore = page_ro.evaluate(
                            "() => { const b = document.querySelector("
                            "'[data-fs-snap-restore]'); return b ? b.disabled : false; }")
                        check("只读：快照创建按钮禁用", bool(ro_create))
                        check("只读：快照恢复按钮禁用", bool(ro_restore))
                    except Exception as exc:              # noqa: BLE001
                        fail_group(["只读：快照创建按钮禁用", "只读：快照恢复按钮禁用"],
                                   f"{type(exc).__name__}: {exc}")
                else:
                    fail_group(["只读：快照创建按钮禁用", "只读：快照恢复按钮禁用"],
                               "没有可验证的快照（快照路由未就绪或创建失败）")
                if sync_task_created:
                    try:
                        page_ro.wait_for_selector(".fs-task", timeout=15000)
                        ro_task = True
                    except Exception:                 # noqa: BLE001
                        ro_task = False
                    check("只读：同步任务行可见", ro_task)
                    if ro_task:
                        flags = page_ro.evaluate(
                            """() => {
                                const btns = [...document.querySelectorAll(
                                    '[data-fs-sync-run], [data-fs-sync-toggle], [data-fs-sync-remove]')];
                                return {n: btns.length,
                                        disabled: btns.length > 0 && btns.every((b) => b.disabled)};
                            }""")
                        check("只读：同步操作按钮禁用",
                              bool(flags.get("disabled")), f"buttons={flags.get('n')}")
                        check("只读：同步提示含同步", "同步" in ro_body)
                else:
                    fail_group(["只读：同步任务行可见", "只读：同步操作按钮禁用"],
                               "没有可验证的同步任务（同步路由或文件共享后端未就绪）")
                page_ro.screenshot(path=str(tmp / "fileshare-readonly.png"))
                ctx_ro.close()

                # ---- 同步任务删除 + 共享删除：回到控制会话，确认层若出现要点确认
                if sync_task_created:
                    ctx_del = browser.new_context(viewport={"width": 1440, "height": 900})
                    page_del = ctx_del.new_page()
                    page_del.goto(base)
                    login_control(page_del)
                    open_window(page_del)
                    try:
                        page_del.wait_for_selector(".fs-task", timeout=15000)
                        page_del.click("[data-fs-sync-remove]")
                        try:
                            page_del.wait_for_selector("#confirm:not([hidden])", timeout=3000)
                            page_del.click("#confirm-yes")
                        except Exception:             # noqa: BLE001 —— 无确认层则直接删除
                            pass
                        page_del.wait_for_selector(".fs-task", state="detached", timeout=15000)
                        check("同步：删除后任务行消失",
                              "UI 同步" not in page_del.inner_text("#fs-sync-list"))
                    except Exception as exc:          # noqa: BLE001
                        check("同步：删除后任务行消失", False,
                              f"{type(exc).__name__}: {exc}")
                    try:
                        page_del.click(".fs-share [data-fs-remove]")
                        page_del.wait_for_selector("#confirm:not([hidden])", timeout=5000)
                        page_del.click("#confirm-yes")
                        page_del.wait_for_selector(".fs-share", state="detached",
                                                   timeout=20000)
                        check("删除：卡片消失",
                              "测试共享" not in page_del.inner_text("#fs-shares"))
                    except Exception as exc:          # noqa: BLE001
                        check("删除：卡片消失", False, f"{type(exc).__name__}: {exc}")
                    page_del.screenshot(path=str(tmp / "fileshare-sync-deleted.png"))
                    ctx_del.close()
                else:
                    check("同步：删除后任务行消失", False, "没有同步任务可删除")
                    check("删除：卡片消失", False, "同步删除上下文未运行")
            finally:
                browser.close()
    except Exception as exc:                          # noqa: BLE001 —— 验收脚本不抛栈
        check("测试执行", False, f"{type(exc).__name__}: {exc}")
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
    return report(tmp)


def report(tmp: Path) -> int:
    total = PASSES + len(FAILS)
    print(f"\n=== {PASSES} PASS / {len(FAILS)} FAIL（共 {total} 项）===")
    if FAILS:
        print("失败项：" + "；".join(FAILS))
    print(f"截图与隔离配置：{tmp}")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
