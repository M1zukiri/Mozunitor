#!/usr/bin/env python3
"""1.2 服务接入契约回归：interface 校验、诊断、高级面板、声明式参数写入。

用法::

    python tools/service_interface_selftest.py

隔离实例：临时配置/状态/动作日志，端口 8351；不碰真实 services.json 与 8090。
全 PASS 返回 0。
"""
from __future__ import annotations

import json
import os
import shutil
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
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from mozunitor.services import contract  # noqa: E402

PORT = 8351
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    if not cond:
        FAILS.append(name)
    return bool(cond)


class StubHandler(BaseHTTPRequestHandler):
    def do_GET(self):                                    # noqa: N802
        body = b'{"models": ["stub-model"], "ok": true}'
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


def build_config(path: Path, *, stub_url: str, settings_file: Path,
                 kill_path: str = "") -> None:
    adv = {
        "id": "adv", "name": "Advanced", "group": "local", "tier": "normal",
        "interface": {
            "version": 1,
            "lifecycle": {
                "status": {"probe": {"kind": "tcp", "host": "127.0.0.1",
                                     "port": PORT}},
                "start": {"unsupported": "测试进程持有"},
                "restart": {"unsupported": "测试进程持有"},
                "stop": {"unsupported": "测试进程持有"},
            },
            "mesh": {"expose": False},
            "advanced": {
                "panels": [{"id": "peek", "title": "Peek", "kind": "http",
                            "url": stub_url, "map": "models"}],
                "settings": [{"id": "listen_port", "label": "监听端口", "type": "int",
                              "min": 1024, "max": 65535,
                              "adapter": {"kind": "json_file",
                                          "path": str(settings_file),
                                          "key": "demo.port"}}],
                "actions": [{"id": "bump", "title": "Bump", "level": "write",
                             "fields": [{"name": "value", "type": "int"}],
                             "adapter": {"kind": "json_file",
                                         "path": str(settings_file),
                                         "key": "demo.value"}}],
            },
        },
    }
    bad = {
        "id": "bad", "name": "Bad", "group": "local", "tier": "normal",
        "interface": {
            "version": 1,
            "lifecycle": {
                "status": {"probe": {"kind": "tcp", "host": "127.0.0.1",
                                     "port": PORT}},
                "start": {"unsupported": "测试"},
                "restart": {"unsupported": "测试"},
                # 故意缺 stop
            },
        },
    }
    cfg = {
        "listen": {"local": {"host": "127.0.0.1", "port": PORT}},
        "node": {"id": "iface-test", "name": "Iface-Test"},
        "mesh": {"enabled": False},
        "peers": {"list": [], "discover": {"tailscale": False}},
        "forwards": {"bind": "127.0.0.1", "ports": []},
        "intervals": {"probe_local_ms": 2000, "sample_local_ms": 60000,
                      "sample_remote_ms": 60000, "peer_poll_ms": 60000,
                      "keepalive_ms": 60000},
        "ui": {}, "relay": {"enabled": False},
        "groups": [{"id": "local", "title": "本地"}],
        "services": [adv, bad],
    }
    if kill_path:
        cfg["services"].append({
            "id": "killer", "name": "Killer", "group": "local", "tier": "optional",
            "probe": {"kind": "tcp", "host": "127.0.0.1", "port": 1},
            "stop": {"kill_first": [{"name": "cmd", "path_contains": kill_path}]},
        })
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


class Client:
    def __init__(self, base: str):
        self.base = base

    def req(self, method: str, path: str, *, body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        hdrs = dict(headers or {})
        if data is not None:
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                return resp.status, json.loads(resp.read() or b"{}")
        except urllib.error.HTTPError as exc:
            try:
                return exc.code, json.loads(exc.read() or b"{}")
            except (ValueError, OSError):
                return exc.code, {}
        except Exception as exc:                         # noqa: BLE001
            return -1, {"error": repr(exc)}


def contract_checks() -> None:
    """纯契约用例：缺类、空 unsupported、expose 无 target、legacy 回落。"""
    base = {"id": "x", "name": "X", "group": "local",
            "interface": {"version": 1, "lifecycle": {
                "status": {"probe": {"kind": "tcp", "host": "127.0.0.1", "port": 1}},
                "start": {"unsupported": "a"}, "restart": {"unsupported": "a"},
                "stop": {"unsupported": "a"}}}}
    check("契约：合法 interface 通过", contract.validate_service(base) == [],
          str(contract.validate_service(base)))
    missing = json.loads(json.dumps(base))
    del missing["interface"]["lifecycle"]["stop"]
    errs = contract.validate_service(missing)
    check("契约：缺 lifecycle.stop 报错", any("stop" in e for e in errs), str(errs))
    empty = json.loads(json.dumps(base))
    empty["interface"]["lifecycle"]["start"]["unsupported"] = ""
    errs = contract.validate_service(empty)
    check("契约：unsupported 空串报错", any("unsupported" in e for e in errs), str(errs))
    expose = json.loads(json.dumps(base))
    expose["interface"]["mesh"] = {"expose": True}
    errs = contract.validate_service(expose)
    check("契约：expose 缺 target 报错", any("target" in e for e in errs), str(errs))
    legacy = {"id": "l", "name": "L", "group": "local",
              "probe": {"kind": "tcp", "host": "127.0.0.1", "port": 1},
              "restart": {"kind": "none"}}
    view = contract.normalize(legacy)
    check("契约：legacy 回落旧字段",
          view["probe"]["port"] == 1 and view["restart"].get("kind") == "none"
          and contract.is_legacy(legacy))
    cat = contract.mesh_catalog({"services": [base]})
    check("契约：未 expose 不进目录", cat == [], str(cat))

    # kill_process 的进程名可写成对象，用路径子串区分同名不同路径的进程
    needle = "\\Ollama\\lib\\ollama\\"
    scoped = {"id": "k", "name": "K", "group": "local",
              "interface": {"version": 1, "lifecycle": {
                  "status": {"probe": {"kind": "tcp", "host": "127.0.0.1", "port": 1}},
                  "start": {"unsupported": "测试"},
                  "restart": {"unsupported": "测试"},
                  "stop": {"kind": "kill_process", "names": [
                      {"name": "llama-server", "path_contains": needle}]}}}}
    errs = contract.validate_service(scoped)
    view = contract.normalize(scoped)["stop"]
    check("契约：kill_process 对象名通过校验",
          not errs and view.get("kill_first") == [
              {"name": "llama-server", "path_contains": needle}],
          f"{errs} {view}")
    broken = json.loads(json.dumps(scoped))
    broken["interface"]["lifecycle"]["stop"]["names"] = [{"path_contains": "x"}]
    check("契约：kill_process 缺 name 报错",
          any("names" in e for e in contract.validate_service(broken)),
          str(contract.validate_service(broken)))
    legacy_kill = contract.kill_entries(
        ["llama-server", {"name": "llama-server", "path_contains": "x"}, "", {"path": "y"}])
    check("契约：kill_first 旧写法保持兼容",
          legacy_kill == [{"name": "llama-server", "path_contains": ""},
                          {"name": "llama-server", "path_contains": "x"}],
          str(legacy_kill))


def main() -> int:
    print("=== service interface selftest (1.2) ===")
    contract_checks()
    stub_srv, stub_port = start_stub()
    tmp = Path(tempfile.mkdtemp(prefix="mozu-iface-"))
    cfg = tmp / "services.json"
    state = tmp / "state"
    settings_file = tmp / "demo-settings.json"
    settings_file.write_text(json.dumps({"demo": {"port": 11434, "value": 1}}),
                             encoding="utf-8")
    # 同名异路径的一对 cmd：把系统 cmd.exe 复制到两个临时目录，用路径限定区分
    sys_cmd = Path(os.environ.get("SystemRoot") or r"C:\Windows") / "System32" / "cmd.exe"
    kill_dir_a = tmp / "killa"
    kill_dir_b = tmp / "killb"
    kill_path = ""
    if os.name == "nt" and sys_cmd.is_file():
        for d in (kill_dir_a, kill_dir_b):
            d.mkdir()
            shutil.copy2(sys_cmd, d / "cmd.exe")
        kill_path = str(kill_dir_a)
    build_config(cfg, stub_url=f"http://127.0.0.1:{stub_port}", settings_file=settings_file,
                 kill_path=kill_path)
    env = dict(os.environ)
    env.update({"MOZU_CONFIG": str(cfg), "MOZU_STATE_DIR": str(state),
                "MOZU_ACTION_LOG": str(tmp / "actions.jsonl"),
                "MOZU_NET_CATEGORY": "Private", "PYTHONIOENCODING": "utf-8"})
    log = (tmp / "server.log").open("ab")
    proc = subprocess.Popen([sys.executable, "-u", str(ROOT / "monitor_server.py")],
                            cwd=str(ROOT), env=env, stdout=log, stderr=log)
    client = Client(f"http://127.0.0.1:{PORT}")
    try:
        up = False
        for _ in range(80):
            code, _ = client.req("GET", "/api/setup/status")
            if code == 200:
                up = True
                break
            time.sleep(0.25)
        check("实例启动", up)
        code, _ = client.req("POST", "/api/setup/complete", body={"password": "password123"})
        check("初始化：口令 200", code == 200, str(code))
        tok = ""
        for _ in range(40):
            try:
                tok = (state / "local-token").read_text(encoding="utf-8").strip()
                break
            except OSError:
                time.sleep(0.1)
        admin = {"X-Mozunitor-Local-Token": tok}

        code, payload = client.req("GET", "/api/state", headers=admin)
        items = {it["id"]: it for g in payload.get("groups", []) for it in g.get("items", [])}
        adv_iface = (items.get("adv") or {}).get("interface") or {}
        bad_iface = (items.get("bad") or {}).get("interface") or {}
        check("诊断：合法服务 interface.valid",
              code == 200 and adv_iface.get("declared") and adv_iface.get("valid"),
              str(adv_iface))
        check("诊断：非法服务列出 lifecycle.stop 错误",
              bad_iface.get("declared") and not bad_iface.get("valid")
              and any("stop" in e for e in bad_iface.get("errors") or []),
              str(bad_iface.get("errors"))[:160])

        code, payload = client.req("GET", "/api/op?id=adv&op=peek", headers=admin)
        text = json.dumps(payload.get("sections") or [], ensure_ascii=False)
        check("高级面板：http 面板返回数据", code == 200 and "stub-model" in text,
              f"{code} {text[:120]}")

        code, _ = client.req("GET", "/api/op?id=adv&op=bump", headers=admin)
        check("高级动作：GET 拒绝 400", code == 400, str(code))
        code, payload = client.req("POST", "/api/op?id=adv&op=bump", body={"value": 7},
                                   headers=admin)
        saved = json.loads(settings_file.read_text(encoding="utf-8"))
        check("高级动作：写入文件", code == 200 and saved["demo"]["value"] == 7,
              f"{code} {saved}")

        code, payload = client.req("GET", "/api/service-settings?id=adv", headers=admin)
        field = ((payload.get("settings") or [None])[0] or {})
        check("声明式参数：读到当前值", code == 200 and field.get("value") == 11434,
              str(field))
        code, payload = client.req("POST", "/api/service-settings",
                                   body={"id": "adv", "values": {"listen_port": 12345}},
                                   headers=admin)
        saved = json.loads(settings_file.read_text(encoding="utf-8"))
        check("声明式参数：写入文件", code == 200 and saved["demo"]["port"] == 12345,
              f"{code} {saved}")
        code, payload = client.req("POST", "/api/service-settings",
                                   body={"id": "adv", "values": {"listen_port": 80}},
                                   headers=admin)
        check("声明式参数：越界被拒", code == 400, f"{code} {str(payload)[:120]}")

        # 按名清理必须限定在声明的路径内：killb 下同名同用途的 cmd 不能被连带杀掉
        if kill_path:
            procs = [subprocess.Popen([str(d / "cmd.exe")], stdin=subprocess.PIPE,
                                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                     for d in (kill_dir_a, kill_dir_b)]
            time.sleep(1.5)
            try:
                code, payload = client.req("POST", "/api/stop", body={"id": "killer"},
                                           headers=admin)
                steps = json.dumps(payload.get("steps") or [], ensure_ascii=False)
                time.sleep(1.0)
                alive = [p.poll() is None for p in procs]
                check("按名清理：只终止路径匹配的进程",
                      code == 200 and alive == [False, True] and "killed" in steps,
                      f"{code} alive={alive} {steps[-200:]}")
            finally:
                for p in procs:
                    if p.poll() is None:
                        p.kill()
                        p.wait()
        else:
            check("按名清理：跳过（没有可复制的 cmd.exe）", True, kill_path)

        security_log = state.parent / "logs" / "security.jsonl"
        actions_log = tmp / "actions.jsonl"
        text = ""
        for path in (security_log, actions_log):
            try:
                text += path.read_text(encoding="utf-8")
            except OSError:
                pass
        check("审计：写操作落盘", "service-settings" in text or "advanced-action" in text,
              text[-200:])
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
        stub_srv.shutdown()
        stub_srv.server_close()
    print(f"\n=== {'全部 PASS' if not FAILS else '存在失败'}（{len(FAILS)} 项失败）===")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
