#!/usr/bin/env python3
"""1.3 文件共享回归：双实例经 mesh 隧道读写共享目录、WebDAV 映射语义、越界与只读拒绝。

用法::

    python tools/fileshare_selftest.py

隔离实例：临时配置/状态/动作日志，端口 8411-8432；不碰真实 services.json，
不创建真实盘符（MOZU_FILESHARE_NO_MOUNT=1）。全 PASS 返回 0。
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

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
USER, PASSWORD = "fileshare01", "FileShare123"
FAILS: list[str] = []


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    if not cond:
        FAILS.append(name)
    return bool(cond)


def build_config(path: Path, *, node_id: str, name: str, local_port: int,
                 net_port: int) -> None:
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
        "services": [{"id": "panel", "name": "Panel", "group": "local",
                      "tier": "core",
                      "probe": {"kind": "tcp", "host": "127.0.0.1",
                                "port": local_port},
                      "restart": {"kind": "none"}}],
    }
    path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


class Instance:
    def __init__(self, name: str, local_port: int, net_port: int, dav_port: int):
        self.name = name
        self.local = local_port
        self.net = net_port
        self.dav_port = dav_port
        self.base = f"http://127.0.0.1:{local_port}"
        self.tmp = Path(tempfile.mkdtemp(prefix=f"mozu-files-{name}-"))
        self.cfg = self.tmp / "services.json"
        self.state = self.tmp / "state"
        self.proc: subprocess.Popen | None = None

    def start(self, node_id: str) -> None:
        build_config(self.cfg, node_id=node_id, name=self.name,
                     local_port=self.local, net_port=self.net)
        env = dict(os.environ)
        env.update({
            "MOZU_CONFIG": str(self.cfg), "MOZU_STATE_DIR": str(self.state),
            "MOZU_ACTION_LOG": str(self.tmp / "actions.jsonl"),
            "MOZU_NET_CATEGORY": "Private", "MOZU_MESH_ALLOW_LOOPBACK": "1",
            "MOZU_FILESHARE_NO_MOUNT": "1",
            "MOZU_FILESHARE_NO_ELEVATE": "1",
            "MOZU_FILESHARE_WEBDAV_PORT": str(self.dav_port),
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
            with urllib.request.urlopen(req, timeout=25) as resp:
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

    def webdav(self) -> tuple[str, str]:
        """返回 (端点源地址, 挂载根路径)；href 用绝对路径，直接拼源地址即可。"""
        path = self.state / "fileshare" / "webdav.json"
        for _ in range(40):
            try:
                info = json.loads(path.read_text(encoding="utf-8"))
                return (f"http://127.0.0.1:{info['port']}",
                        f"/r/{info['token']}")
            except (OSError, ValueError, KeyError):
                time.sleep(0.1)
        raise RuntimeError(f"{self.name} 没有生成 WebDAV 端点")


def dav(inst: Instance, method: str, path: str, *, body: bytes | None = None,
        headers: dict | None = None, origin: str | None = None):
    base = origin or inst.webdav()[0]
    url = base.rstrip("/") + path
    hdrs = dict(headers or {})
    req = urllib.request.Request(url, data=body, method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=25) as resp:
            return resp.status, resp.read(), dict(resp.headers)
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read(), dict(exc.headers)
    except Exception as exc:                             # noqa: BLE001
        return -1, repr(exc).encode(), {}


def propfind(inst: Instance, path: str) -> tuple[int, str]:
    code, body, _ = dav(inst, "PROPFIND", path,
                        headers={"Depth": "1", "Content-Type": "application/xml"})
    return code, body.decode("utf-8", "replace")


def wait_for(fn, seconds: float = 20.0, interval: float = 0.5):
    deadline = time.time() + seconds
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval)
    return last


def main() -> int:
    print("=== fileshare selftest (1.3) ===")
    ports: list[int] = []
    while len(ports) < 6:
        p = free_port()
        if p not in ports and all(abs(p - q) > 1 for q in ports):
            ports.append(p)
    a = Instance("node-a", ports[0], ports[1], ports[2])
    b = Instance("node-b", ports[3], ports[4], ports[5])
    share_root = Path(tempfile.mkdtemp(prefix="mozu-share-"))
    (share_root / "sub").mkdir()
    (share_root / "hello.txt").write_bytes(b"hello fileshare\n")
    (share_root / "中文名.txt").write_bytes("中文内容\n".encode("utf-8"))
    try:
        a.start("node-a")
        b.start("node-b")
        check("双实例启动", True)
        for inst in (a, b):
            code, payload = inst.req("POST", "/api/setup/complete",
                                     body={"username": USER, "password": PASSWORD})
            check(f"初始化：{inst.name}", code == 200, str(code))

        # A 开放共享目录（读写 + 只读各一）
        code, payload = a.req("POST", "/api/fileshare/share",
                              body={"op": "add", "name": "文档", "path": str(share_root),
                                    "access": "write"}, headers=a.admin())
        check("共享：A 添加读写共享", code == 200 and payload.get("ok"), str(payload)[:160])
        readme = Path(tempfile.mkdtemp(prefix="mozu-share-ro-"))
        (readme / "ro.txt").write_text("read only\n", encoding="utf-8")
        code, payload = a.req("POST", "/api/fileshare/share",
                              body={"op": "add", "name": "只读", "path": str(readme),
                                    "access": "read"}, headers=a.admin())
        check("共享：A 添加只读共享", code == 200 and payload.get("ok"), str(payload)[:160])
        code, payload = a.req("POST", "/api/fileshare/share",
                              body={"op": "add", "name": "越界", "path": "C:\\",
                                    "access": "read"}, headers=a.admin())
        check("共享：拒绝磁盘根目录", code == 400, str(payload)[:160])

        # B 连接 A（同账号同口令 → 控制权）
        code, payload = b.req("POST", "/api/mesh/connect",
                              body={"ip": "127.0.0.1", "port": a.net},
                              headers=b.admin())
        check("mesh：B 连接 A", code == 200 and payload.get("peer"), str(payload)[:160])

        def _state_has_shares():
            code, payload = b.req("GET", "/api/fileshare/state", headers=b.admin())
            rows = payload.get("peers") or []
            for row in rows:
                if row.get("id") == "node-a" and row.get("shares"):
                    return row
            return None

        row = wait_for(_state_has_shares, 20)
        check("state：B 看到 A 的共享目录",
              bool(row) and any(s.get("name") == "文档" for s in row["shares"]),
              str(row)[:160])
        check("state：B 看到只读标记",
              bool(row) and any(s.get("name") == "只读" and s.get("access") == "read"
                                for s in row["shares"]), str(row)[:160])
        check("state：挂载未启用", not (b.req("GET", "/api/fileshare/state",
                                             headers=b.admin())[1].get("mount") or {}
                                        ).get("mounted"))
        code, payload = b.req("POST", "/api/fileshare/mount", body={"letter": "Z"},
                              headers=b.admin())
        check("挂载：测试环境禁用盘符操作", code == 409, str(payload)[:120])

        code, payload = b.req("GET", "/api/fileshare/limit", headers=b.admin())
        check("限制：读取单文件上限",
              code == 200 and isinstance(payload.get("limit"), int),
              str(payload)[:120])
        code, payload = b.req("POST", "/api/fileshare/limit", body={},
                              headers=b.admin())
        check("限制：测试环境禁用提权",
              code == 409 and "禁用" in str(payload.get("error")),
              str(payload)[:120])
        from mozunitor.fileshare import limit as dav_limit
        if not dav_limit.is_admin():
            ok, message = dav_limit.apply_limit()
            check("限制：非管理员拒绝写入并说明原因",
                  (not ok) and "管理员" in message, message)
        else:
            check("限制：以管理员运行，跳过非管理员断言", True)
        state_dir = a.state
        check("限制：状态文件只允许状态目录内的固定路径",
              dav_limit.status_allowed(str(dav_limit.status_path(state_dir)),
                                       state_dir)
              and not dav_limit.status_allowed("C:\\Windows\\evil.json", state_dir))

        dav_origin, dav_root = b.webdav()
        check("WebDAV：B 端点已生成", "127.0.0.1" in dav_origin,
              dav_origin + dav_root)

        code, body = propfind(b, dav_root + "/")
        check("WebDAV：根目录列出设备", code == 207 and "node-a" in body, f"{code} {body[:120]}")

        # 找到设备目录的 href（名字可能被净化）
        import re
        hrefs = re.findall(r"<D:href>([^<]+)</D:href>", body)
        peer_href = next((h for h in hrefs if "node-a" in h), "")
        check("WebDAV：设备目录可见", bool(peer_href), str(hrefs)[:160])

        code, body = propfind(b, peer_href)
        share_ids = re.findall(r"<D:href>([^<]+)</D:href>", body)
        doc_href = next((h for h in share_ids if h.rstrip("/").endswith("/文档")
                         or "%E6%96%87%E6%A1%A3" in h), "")
        check("WebDAV：共享目录可见", bool(doc_href), str(share_ids)[:200])

        code, data, _ = dav(b, "GET", doc_href + "hello.txt")
        check("WebDAV：读文件", code == 200 and data == b"hello fileshare\n",
              f"{code} {data[:40]!r}")

        code, data, _ = dav(b, "GET", doc_href + "%E4%B8%AD%E6%96%87%E5%90%8D.txt")
        check("WebDAV：中文文件名往返", code == 200 and "中文内容".encode() in data,
              f"{code} {data[:40]!r}")

        code, data, _ = dav(b, "GET", doc_href + "hello.txt",
                            headers={"Range": "bytes=0-4"})
        check("WebDAV：Range 206", code == 206 and data == b"hello", f"{code} {data!r}")

        code, data, _ = dav(b, "PUT", doc_href + "uploaded.txt",
                            body=b"from consumer\n",
                            headers={"Content-Type": "application/octet-stream"})
        check("WebDAV：写文件", code in (200, 201, 204), f"{code} {data[:80]!r}")
        check("WebDAV：写入落到 A 的共享目录",
              (share_root / "uploaded.txt").read_text(encoding="utf-8") == "from consumer\n")

        code, data, _ = dav(b, "MKCOL", doc_href + "newdir")
        check("WebDAV：建目录", code in (200, 201), f"{code}")
        check("WebDAV：目录落到 A", (share_root / "newdir").is_dir())

        src = doc_href + "uploaded.txt"
        dst = doc_href + "moved.txt"
        code, data, _ = dav(b, "MOVE", src,
                            headers={"Destination": dav_origin + dst})
        check("WebDAV：改名", code in (200, 201, 204), f"{code} {data[:80]!r}")
        code, data, _ = dav(b, "DELETE", dst)
        check("WebDAV：删除", code in (200, 204), f"{code}")
        check("WebDAV：文件确实删除", not (share_root / "moved.txt").exists())

        # 只读共享
        code, body = propfind(b, peer_href)
        ro_href = next((h for h in re.findall(r"<D:href>([^<]+)</D:href>", body)
                        if h.rstrip("/").endswith("只读")
                        or "%E5%8F%AA%E8%AF%BB" in h), "")
        check("WebDAV：只读共享可见", bool(ro_href), str(ro_href))
        if ro_href:
            code, _, _ = dav(b, "PUT", ro_href + "x.txt", body=b"x",
                             headers={"Content-Type": "application/octet-stream"})
            check("WebDAV：只读共享拒绝写入", code == 403, str(code))
            code, _, _ = dav(b, "DELETE", ro_href + "ro.txt")
            check("WebDAV：只读共享拒绝删除", code == 403, str(code))

        # 越界
        code, _, _ = dav(b, "GET", doc_href + "..%2F..%2Fsecret.txt")
        check("WebDAV：路径穿越被拒", code in (400, 404), str(code))

        # ---- 共享级快照：创建 → 改文件 → 计划 → 安全恢复
        code, apayload = a.req("GET", "/api/fileshare/state", headers=a.admin())
        share_id = next((s["id"] for s in (apayload.get("shares") or [])
                         if s.get("name") == "文档"), "")
        code, payload = a.req("POST", "/api/fileshare/snapshot",
                              body={"op": "create", "share": share_id},
                              headers=a.admin())
        snap_ts = str((payload.get("snapshot") or {}).get("ts") or "")
        check("快照：创建成功", code == 200 and bool(snap_ts), str(payload)[:120])
        original_hello = (share_root / "hello.txt").read_bytes()
        (share_root / "hello.txt").write_bytes(b"changed after snapshot\n")
        (share_root / "after-snapshot.txt").write_bytes(b"keep me\n")
        code, payload = a.req("POST", "/api/fileshare/snapshot",
                              body={"op": "plan", "share": share_id, "ts": snap_ts},
                              headers=a.admin())
        plan = payload.get("plan") or {}
        overwrites = [f["path"] for f in (plan.get("files") or [])
                      if f.get("action") == "overwrite"]
        extras = [f["path"] for f in (plan.get("extra") or [])]
        check("快照：计划列出待覆盖文件", "hello.txt" in overwrites, str(plan.get("counts")))
        check("快照：计划把新增文件列为 extra", "after-snapshot.txt" in extras,
              str(extras)[:120])
        code, payload = a.req("POST", "/api/fileshare/snapshot",
                              body={"op": "restore", "share": share_id, "ts": snap_ts,
                                    "paths": overwrites}, headers=a.admin())
        check("快照：安全恢复旧内容", code == 200
              and (share_root / "hello.txt").read_bytes() == original_hello,
              str(payload)[:120])
        check("快照：恢复不删除快照后新增文件",
              (share_root / "after-snapshot.txt").exists())

        # ---- 冲突副本视图：列出 + 文本差异 + 二进制/元数据排除
        (share_root / "conflict-orig.txt").write_bytes(b"new line\n")
        (share_root / "conflict-orig.conflict-node-a-20260101-000000.txt").write_bytes(
            b"old line\n")
        (share_root / "conflict-bin.bin").write_bytes(b"new\x00data")
        (share_root / "conflict-bin.conflict-node-a-20260101-000000.bin").write_bytes(
            b"old\x00data")
        (share_root / ".sync").mkdir(exist_ok=True)
        (share_root / ".sync" / "meta.conflict-node-a-20260101-000000.txt").write_bytes(
            b"meta")
        code, payload = a.req("GET", "/api/fileshare/conflicts", headers=a.admin())
        rows = payload.get("conflicts") or []
        names = {str(r.get("name") or "") for r in rows}
        check("冲突视图：列出冲突副本", code == 200
              and "conflict-orig.conflict-node-a-20260101-000000.txt" in names,
              str(payload)[:160])
        check("冲突视图：不列 .sync 元数据",
              not any("meta.conflict-" in n for n in names))
        hit = next((r for r in rows
                    if r.get("name") == "conflict-orig.conflict-node-a-20260101-000000.txt"), None)
        if hit:
            q = (f"?root={hit['root']}&path={hit['path']}")
            code, detail_payload = a.req("GET", "/api/fileshare/conflict" + q,
                                         headers=a.admin())
            diff = str(((detail_payload.get("conflict") or {}).get("diff") or ""))
            check("冲突视图：文本差异含两侧内容", code == 200
                  and "old line" in diff and "new line" in diff, diff[:160])
        binary = next((r for r in rows
                       if r.get("name") == "conflict-bin.conflict-node-a-20260101-000000.bin"), None)
        if binary:
            q = (f"?root={binary['root']}&path={binary['path']}")
            code, detail_payload = a.req("GET", "/api/fileshare/conflict" + q,
                                         headers=a.admin())
            note = str((detail_payload.get("conflict") or {}).get("note") or "")
            check("冲突视图：二进制不生成文本差异", code == 200 and "二进制" in note,
                  note[:120])

        # ---- 阶段二：双实例真实同步（B 的本地目录 ↔ A 的「文档」共享）
        code, apayload = a.req("GET", "/api/fileshare/state", headers=a.admin())
        share_id = next((s["id"] for s in (apayload.get("shares") or [])
                         if s.get("name") == "文档"), "")
        sync_local = Path(tempfile.mkdtemp(prefix="mozu-sync-local-"))
        code, payload = b.req("POST", "/api/fileshare/sync",
                              body={"op": "add", "name": "同步文档",
                                    "local_path": str(sync_local),
                                    "peer_id": "node-a", "share_id": share_id,
                                    "peer_name": "node-a", "share_name": "文档",
                                    "mode": "both"}, headers=b.admin())
        tasks = payload.get("tasks") or []
        task_id = str(tasks[0].get("id") or "") if tasks else ""
        check("同步：创建任务", code == 200 and bool(task_id), str(payload)[:160])
        check("同步：任务出现在 state",
              any(t.get("id") == task_id
                  for t in (b.req("GET", "/api/fileshare/state", headers=b.admin())[1]
                            .get("sync", {}).get("tasks") or [])), task_id)

        (sync_local / "local-sync.txt").write_bytes(b"from local\n")
        got = wait_for(lambda: (share_root / "local-sync.txt").exists()
                       and (share_root / "local-sync.txt").read_bytes() == b"from local\n",
                       40)
        check("同步：本地新建上传到对端", bool(got))

        (share_root / "remote-sync.txt").write_bytes(b"from remote\n")
        got = wait_for(lambda: (sync_local / "remote-sync.txt").exists()
                       and (sync_local / "remote-sync.txt").read_bytes() == b"from remote\n",
                       40)
        check("同步：远端新建拉回本地", bool(got))

        (sync_local / "local-sync.txt").unlink()
        got = wait_for(lambda: not (share_root / "local-sync.txt").exists(), 40)
        check("同步：本地删除传播到对端", bool(got))
        archived = list(a.state.glob(f"fileshare/archive/{share_id}/*/local-sync.txt"))
        check("同步：对端删除前进入共享归档", bool(archived), str(archived)[:120])

        (sync_local / "conflict.txt").write_bytes(b"base\n")
        got = wait_for(lambda: (share_root / "conflict.txt").exists(), 40)
        check("同步：冲突用例基线就绪", bool(got))
        (sync_local / "conflict.txt").write_bytes(b"local-v2\n")
        (share_root / "conflict.txt").write_bytes(b"remote-v2\n")

        def _conflict_copy():
            local = [p.name for p in sync_local.glob("conflict.conflict-*")]
            remote = [p.name for p in share_root.glob("conflict.conflict-*")]
            return local + remote

        got = wait_for(_conflict_copy, 60)
        check("同步：双侧修改产生冲突副本", bool(got), str(got)[:120])

        code, payload = b.req("POST", "/api/fileshare/sync",
                              body={"op": "remove", "id": task_id},
                              headers=b.admin())
        check("同步：删除任务", code == 200
              and all(t.get("id") != task_id for t in (payload.get("tasks") or [])),
              str(payload)[:120])

        # A 重启后自动恢复
        a.stop()
        time.sleep(1.0)
        code, _, _ = dav(b, "GET", doc_href + "hello.txt")
        check("WebDAV：A 离线时读失败", code in (500, 502, 503), str(code))
        a.start("node-a")
        code, payload = b.req("POST", "/api/mesh/connect",
                              body={"ip": "127.0.0.1", "port": a.net},
                              headers=b.admin())
        check("mesh：A 重启后 B 重新连接", code == 200, str(code))

        def _read_ok():
            code, data, _ = dav(b, "GET", doc_href + "hello.txt")
            return (code, data) if code == 200 else None
        got = wait_for(_read_ok, 25)
        check("WebDAV：A 恢复后可读", bool(got) and got[1] == b"hello fileshare\n",
              str(got)[:80])
    finally:
        for inst in (a, b):
            inst.stop()
    print(f"\n=== {'全部 PASS' if not FAILS else '存在失败'}（{len(FAILS)} 项失败）===")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
