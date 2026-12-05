#!/usr/bin/env python3
"""文件共享阶段二同步引擎自测：假 peer + 临时目录，不碰真实 ``.state``、不联网。

用法::

    python tools/fileshare_sync_selftest.py

覆盖：本地/远端新建、双侧修改冲突副本、删除传播与归档、只拉取模式、
上传/下载断点续传、失败重试上限、离线等待与恢复、协议 ``part``/``archive``、
任务校验；全部用例自动等待。全 PASS 返回 0。
"""
from __future__ import annotations

import json
import os
import shutil
import socket
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except (AttributeError, OSError, ValueError):
    pass

from mozunitor.fileshare.protocol import FileshareClient, FileshareError, serve_connection
from mozunitor.fileshare import protocol as fileshare_protocol

# 测试里直接改共享目录文件系统（不经过协议写），把服务端快照 TTL 归零以便立刻可见；
# 生产默认 30 s，靠共享级 epoch 在协议写/删/移动时立即失效。
fileshare_protocol.MANIFEST_TTL_S = 0.0
from mozunitor.fileshare.shares import ShareStore
from mozunitor.fileshare import snapshot
from mozunitor.fileshare import sync as fileshare_sync
from mozunitor.fileshare.sync import CHUNK, SyncEngine, SyncError, SyncStore

CHECKS: list[str] = []
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    (CHECKS if cond else FAILS).append(name)
    return bool(cond)


def wait_until(fn, timeout: float = 20.0, interval: float = 0.1):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = fn()
        if value:
            return value
        time.sleep(interval)
    return False


class Ctl:
    """故障注入开关：模拟上传/下载中途断连。"""

    def __init__(self):
        self.reset()

    def reset(self) -> None:
        self.factory_fail = False
        self.upload_mode = "normal"          # normal | once | always
        self.download_mode = "normal"        # normal | once
        self.upload_failed = False
        self.download_failed = False
        self.upload_offsets: list[int] = []
        self.download_offsets: list[int] = []
        self.upload_attempts = 0
        self.download_reads = 0
        self.sha256_calls = 0
        self.sig_calls = 0
        self.page_calls = 0
        self.root = "selftest-root"
        self.root_mode = "fresh"


class FlakyClient:
    """包装 FileshareClient：按 Ctl 在传输中途抛 OSError。"""

    chunk = CHUNK

    def __init__(self, inner: FileshareClient, ctl: Ctl):
        self._inner = inner
        self._ctl = ctl

    def __getattr__(self, name):
        return getattr(self._inner, name)

    def write(self, share: str, path: str, offset: int, total: int, data: bytes):
        ctl = self._ctl
        if ctl.upload_mode == "always":
            ctl.upload_attempts += 1
            raise OSError("模拟上传持续失败")
        if ctl.upload_mode == "once" and not ctl.upload_failed and data:
            self._inner.write(share, path, offset, total, data)   # 先写一块再断
            ctl.upload_failed = True
            ctl.upload_attempts += 1
            raise OSError("模拟上传连接中断")
        ctl.upload_offsets.append(int(offset))
        return self._inner.write(share, path, offset, total, data)

    def sha256(self, share: str, path: str) -> str:
        self._ctl.sha256_calls += 1
        return self._inner.sha256(share, path)

    def manifest_sig(self, share: str, path: str = "") -> tuple[str, int]:
        self._ctl.sig_calls += 1
        return self._inner.manifest_sig(share, path)

    def request(self, op: str, *, body: bytes = b"", **params):
        if op == "manifest_sig":
            self._ctl.sig_calls += 1
        reply, data = self._inner.request(op, body=body, **params)
        if op == "manifest_sig" and isinstance(reply, dict):
            reply = dict(reply)
            if self._ctl.root:
                reply["root"] = self._ctl.root
            if self._ctl.root_mode:
                reply["root_mode"] = self._ctl.root_mode
            else:
                reply.pop("root_mode", None)
        return reply, data

    def manifest_page(self, share: str, path: str = "", cursor: int = 0,
                      sig: str | None = None, limit: int = 2000) -> dict:
        self._ctl.page_calls += 1
        return self._inner.manifest_page(share, path, cursor=cursor,
                                         sig=sig, limit=limit)

    def read(self, share: str, path: str, offset: int, size: int):
        ctl = self._ctl
        ctl.download_reads += 1
        if ctl.download_mode == "once" and not ctl.download_failed:
            if ctl.download_reads >= 2:                            # 第一块已落盘
                ctl.download_failed = True
                raise OSError("模拟下载连接中断")
        ctl.download_offsets.append(int(offset))
        return self._inner.read(share, path, offset, size)


class FakePeer:
    """一条 TCP 监听 + ShareStore，模拟 mesh 隧道另一端的共享节点。"""

    def __init__(self, store: ShareStore, node: dict, archive=None,
                 state_dir=None):
        self.store = store
        self.node = node
        self.archive = archive
        self.state_dir = state_dir
        self.peer_id = str(node.get("id") or "")
        self.running = False
        self._stop = False
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(16)
        self.sock.settimeout(0.2)
        self.port = int(self.sock.getsockname()[1])
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def start(self) -> None:
        if self.running:
            return
        self.running = True
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop:
            try:
                conn, _addr = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn) -> None:
        try:
            serve_connection(conn, store=self.store, peer_id=self.peer_id,
                             node=self.node, archive=self.archive,
                             state_dir=self.state_dir, timeout=10.0)
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def stop(self) -> None:
        self.running = False
        self._stop = True
        try:
            self.sock.close()
        except OSError:
            pass


def main() -> int:
    print("=== fileshare sync selftest ===")
    tmp = Path(tempfile.mkdtemp(prefix="mozu-sync-"))
    remote_root = tmp / "remote"
    local_root = tmp / "local"
    remote_root.mkdir()
    local_root.mkdir()
    (local_root / "sub").mkdir()
    share_store = ShareStore(tmp / "shares.json")
    share_store.add("共享", str(remote_root), "write")
    share_id = str(share_store.list()[0]["id"])
    ctl = Ctl()
    archive_calls: list[tuple[str, str]] = []
    state_dir = tmp / "state"
    store = SyncStore(tmp / "sync.json")
    archive_when: dict = {"at": None}
    archive_copy_on: dict = {"on": False}

    def remember_archive(share: dict, rel: str, link: bool = False) -> None:
        archive_calls.append((str((share or {}).get("id") or ""), str(rel)))
        if str(rel) == "归档异常.txt":
            raise RuntimeError("模拟共享归档失败")
        if not archive_copy_on["on"]:
            return
        target = Path(str((share or {}).get("path") or "")) / str(rel)
        if target.is_file():
            snapshot.archive_copy(state_dir, str(share["id"]), target, str(rel),
                                  now=archive_when["at"])

    peer_state = {"peer": None}

    def make_peer() -> FakePeer:
        return FakePeer(share_store, {"id": "p1", "name": "假节点"},
                        archive=remember_archive, state_dir=state_dir)

    peer_state["peer"] = make_peer()
    peer_state["peer"].start()

    def peers() -> list[dict]:
        peer = peer_state["peer"]
        return [{"id": "p1", "name": "假节点", "online": bool(peer and peer.running),
                 "fileshare": True, "port": peer.port if peer else 0}]

    def opener(item: dict):
        return socket.create_connection(("127.0.0.1", int(item["port"])), timeout=8.0)

    def client_factory(row: dict) -> FlakyClient:
        if ctl.factory_fail:
            raise FileshareError("E_CONN", "模拟连接失败")
        return FlakyClient(FileshareClient(row, opener), ctl)

    def make_engine() -> SyncEngine:
        return SyncEngine(state_dir=state_dir, store=store,
                          client_factory=client_factory, peers=peers)

    engine = make_engine()

    def task_row(task_id: str) -> dict:
        return next((row for row in engine.status() if row["id"] == task_id), {})

    def run_and_wait(task_id: str, timeout: float = 40.0) -> bool:
        before = float(task_row(task_id).get("last_run") or 0)
        engine.run_now(task_id)

        def finished():
            row = task_row(task_id)
            return (float(row.get("last_run") or 0) > before
                    and not row.get("progress", {}).get("running"))
        return bool(wait_until(finished, timeout))

    def archive_files(task_id: str, name: str) -> list[Path]:
        root = state_dir / "fileshare" / "archive" / task_id
        return sorted(root.rglob(name)) if root.is_dir() else []

    def xfer_record(task_id: str, rel: str) -> dict:
        path = state_dir / "fileshare" / "xfer" / f"{task_id}.json"
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}
        return dict((raw.get("files") or {}).get(rel) or {})

    try:
        # ---------------------------------------------------------- 校验
        def expect_error(label: str, fn) -> None:
            try:
                fn()
            except SyncError:
                check(label, True, "")
            except Exception as exc:                     # noqa: BLE001
                check(label, False, f"{type(exc).__name__}: {exc}")
            else:
                check(label, False, "没有抛出 SyncError")

        task = store.add(name="双向同步", local_path=str(local_root),
                         peer_id="p1", share_id=share_id,
                         peer_name="假节点", share_name="共享")
        task_id = str(task["id"])
        check("任务：创建成功且字段齐全",
              len(task_id) == 6 and task["mode"] == "both"
              and task["enabled"] is True
              and task["state"] == "idle" and task["waiting_reason"] == ""
              and float(task["next_try"]) == 0
              and task["stats"] == {"files": 0, "bytes_in": 0, "bytes_out": 0,
                                    "conflicts": 0, "deletes": 0},
              str(task)[:160])
        expect_error("校验：相对 local_path 被拒",
                     lambda: store.add(name="x", local_path="relative",
                                       peer_id="p1", share_id=share_id))
        expect_error("校验：重复 local_path 被拒",
                     lambda: store.add(name="x", local_path=str(local_root),
                                       peer_id="p1", share_id=share_id))
        expect_error("校验：嵌套 local_path 被拒",
                     lambda: store.add(name="x", local_path=str(local_root / "sub"),
                                       peer_id="p1", share_id=share_id))
        expect_error("校验：非法 mode 被拒",
                     lambda: store.add(name="x", local_path=str(local_root),
                                       peer_id="p1", share_id=share_id, mode="down"))
        expect_error("校验：remote_path 含 .. 被拒",
                     lambda: store.add(name="x", local_path=str(local_root),
                                       peer_id="p1", share_id=share_id,
                                       remote_path="../etc"))
        expect_error("校验：remote_path 绝对路径被拒",
                     lambda: store.add(name="x", local_path=str(local_root),
                                       peer_id="p1", share_id=share_id,
                                       remote_path="C:\\Windows"))
        expect_error("校验：名称超长被拒",
                     lambda: store.add(name="名" * 33, local_path=str(local_root),
                                       peer_id="p1", share_id=share_id))
        expect_error("校验：update 非法 mode 被拒",
                     lambda: store.update(task_id, mode="up"))
        expect_error("校验：run_now 未知任务报错",
                     lambda: engine.run_now("ffffff"))
        other = tmp / "other"
        other.mkdir()
        ghost = store.add(name="离线设备", local_path=str(other), peer_id="ghost",
                          share_id="ffffff")
        check("校验：允许先建任务（设备可不存在）", bool(ghost.get("id")))
        check("校验：移除任务", store.remove(str(ghost["id"])) is True)

        # ---------------------------------------------------------- 归档清理
        archive_root = state_dir / "fileshare" / "archive" / "old"
        old_day = archive_root / "2020-01-01"
        fresh_day = archive_root / "2099-01-01"
        old_day.mkdir(parents=True)
        (old_day / "x.txt").write_text("旧归档", encoding="utf-8")
        fresh_day.mkdir(parents=True)
        engine.start()
        engine.stop()
        check("启动时清理 30 天前归档", not old_day.exists() and fresh_day.exists())

        # ---------------------------------------------------------- 1 本地新建
        (local_root / "本地新.txt").write_text("本地内容", encoding="utf-8")
        check("1 本地新建：运行完成", run_and_wait(task_id))
        check("1 本地新建文件 → 远端出现且内容一致",
              bool(wait_until(lambda: (remote_root / "本地新.txt").is_file()
                              and (remote_root / "本地新.txt").read_text(
                                  encoding="utf-8") == "本地内容", 10)))
        row = task_row(task_id)
        progress = row.get("progress") or {}
        check("status：progress/state 字段齐全",
              set(progress) == {"running", "phase", "done", "total", "bytes",
                                "speed_bps"} and progress["running"] is False
              and row.get("state") == "idle" and row.get("waiting_reason") == ""
              and float(row.get("next_try") or 0) == 0 and row.get("resume") == 0
              and float(row.get("last_ok") or 0) > 0, str(row)[:200])
        check("status：error 为空、stats 记录",
              row.get("error") == "" and row["stats"]["files"] >= 1
              and row["stats"]["bytes_out"] > 0, str(row.get("stats")))
        store.update(task_id, enabled=False)
        check("status：暂停任务显示 paused", task_row(task_id).get("state") == "paused")
        store.update(task_id, enabled=True)
        check("status：恢复后回到 idle", task_row(task_id).get("state") == "idle")
        base_file = state_dir / "fileshare" / "sync" / f"{task_id}.json"
        dumped = json.loads(base_file.read_text(encoding="utf-8")) if base_file.is_file() else {}
        check("base 快照：含哈希与尺寸",
              "本地新.txt" in dumped and len(str(dumped["本地新.txt"].get("hash"))) == 64,
              str(dumped)[:120])

        # ---------------------------------------------------------- 2 远端新建
        (remote_root / "远端新.txt").write_text("远端内容", encoding="utf-8")
        check("2 远端新建：运行完成", run_and_wait(task_id))
        check("2 远端新建文件 → 本地出现且内容一致",
              bool(wait_until(lambda: (local_root / "远端新.txt").is_file()
                              and (local_root / "远端新.txt").read_text(
                                  encoding="utf-8") == "远端内容", 10)))

        (local_root / "本地新.txt").write_text("本地内容二", encoding="utf-8")
        archive_calls.clear()
        run_and_wait(task_id)
        check("2 推送覆盖：远端内容更新",
              (remote_root / "本地新.txt").read_text(encoding="utf-8") == "本地内容二")
        check("2 归档回调：覆盖已有远端文件前调用",
              (share_id, "本地新.txt") in archive_calls, str(archive_calls))

        # ---------------------------------------------------------- 3 冲突
        conflict_local = local_root / "冲突.txt"
        conflict_remote = remote_root / "冲突.txt"
        conflict_local.write_text("初始内容", encoding="utf-8")
        run_and_wait(task_id)
        wait_until(lambda: conflict_remote.is_file(), 10)
        base_time = time.time() - 120
        conflict_local.write_text("本地版本", encoding="utf-8")
        os.utime(conflict_local, ns=(int(base_time * 1e9), int(base_time * 1e9)))
        conflict_remote.write_text("远端版本", encoding="utf-8")
        newer = int((base_time + 60) * 1e9)
        os.utime(conflict_remote, ns=(newer, newer))
        check("3 双侧修改：运行完成", run_and_wait(task_id))

        def conflict_ok():
            locals_ = [p for p in local_root.iterdir()
                       if p.is_file() and ".conflict-" in p.name]
            if not locals_:
                return False
            return (conflict_local.read_text(encoding="utf-8") == "远端版本"
                    and conflict_remote.read_text(encoding="utf-8") == "远端版本")
        check("3 双侧修改 → 冲突副本且两边原文件都在",
              bool(wait_until(conflict_ok, 10)))
        copies = [p for p in local_root.iterdir()
                  if p.is_file() and ".conflict-" in p.name]
        check("3 冲突副本命名与内容",
              bool(copies) and any(".conflict-假节点-" in p.name and p.suffix == ".txt"
                                   for p in copies)
              and all(p.read_text(encoding="utf-8") == "本地版本" for p in copies)
              and all((remote_root / p.name).is_file()
                      and (remote_root / p.name).read_text(encoding="utf-8") == "本地版本"
                      for p in copies),
              str([p.name for p in copies]))
        row = task_row(task_id)
        check("3 冲突计数", row["stats"]["conflicts"] >= 1, str(row["stats"]))

        # ---------------------------------------------------------- 4 删除传播
        delete_local_src = local_root / "删本地.txt"
        delete_local_src.write_text("删除内容A", encoding="utf-8")
        run_and_wait(task_id)
        wait_until(lambda: (remote_root / "删本地.txt").is_file(), 10)
        delete_local_src.unlink()
        run_and_wait(task_id)
        check("4 本地删除 → 远端删除",
              bool(wait_until(lambda: not (remote_root / "删本地.txt").exists(), 10)))
        archived = archive_files(task_id, "删本地.txt")
        check("4 本地删除 → 远端内容进归档",
              bool(archived) and archived[0].read_text(encoding="utf-8") == "删除内容A",
              str([p.name for p in archived]))
        check("4 归档回调：删除远端文件前调用",
              any(rel == "删本地.txt" for _share, rel in archive_calls))

        delete_remote_src = local_root / "删远端.txt"
        delete_remote_src.write_text("删除内容B", encoding="utf-8")
        run_and_wait(task_id)
        wait_until(lambda: (remote_root / "删远端.txt").is_file(), 10)
        (remote_root / "删远端.txt").unlink()
        run_and_wait(task_id)
        check("4 远端删除 → 本地删除",
              bool(wait_until(lambda: not delete_remote_src.exists(), 10)))
        archived = archive_files(task_id, "删远端.txt")
        check("4 远端删除 → 本地进归档",
              bool(archived) and archived[0].read_text(encoding="utf-8") == "删除内容B",
              str([p.name for p in archived]))
        check("4 删除计数", task_row(task_id)["stats"]["deletes"] >= 2,
              str(task_row(task_id)["stats"]))

        # ---------------------------------------------------------- 4b 排除规则
        store.update(task_id, ignore=["忽略/**"])
        check("4b 任务保存排除规则",
              task_row(task_id).get("ignore") == ["忽略/**"],
              str(task_row(task_id).get("ignore")))
        (local_root / "忽略").mkdir()
        (local_root / "忽略" / "x.txt").write_text("不参与", encoding="utf-8")
        (local_root / "保留.txt").write_text("要参与", encoding="utf-8")
        run_and_wait(task_id)
        check("4b 排除规则：命中目录不上传、也不删除本地文件",
              bool(wait_until(lambda: (remote_root / "保留.txt").is_file(), 10))
              and not (remote_root / "忽略").exists()
              and (local_root / "忽略" / "x.txt").is_file())
        store.update(task_id, ignore=[])
        (local_root / "忽略" / "x.txt").unlink()
        (local_root / "忽略").rmdir()

        # ---------------------------------------------------------- 4c 远端删除记忆
        archive_copy_on["on"] = True
        archive_when["at"] = time.time() - 60

        def remote_delete(rel: str, text: str, local_mtime: float) -> None:
            remote_file = remote_root / rel
            remote_file.parent.mkdir(parents=True, exist_ok=True)
            remote_file.write_text(text, encoding="utf-8")
            deleter = FileshareClient(
                {"id": "p1", "port": peer_state["peer"].port}, opener)
            try:
                deleter.delete(share_id, rel)
            finally:
                deleter.close()
            local_file = local_root / rel
            local_file.parent.mkdir(parents=True, exist_ok=True)
            local_file.write_text(text, encoding="utf-8")
            ns = int(local_mtime * 1e9)
            os.utime(local_file, ns=(ns, ns))

        remote_delete("墓碑A/旧.txt", "旧内容", time.time() - 120)
        run_and_wait(task_id)
        check("4c 远端已删且本地未改 → 不再推回，本地按删除处理",
              bool(wait_until(lambda: not (local_root / "墓碑A" / "旧.txt").exists(), 10))
              and not (remote_root / "墓碑A" / "旧.txt").exists()
              and any(p.read_text(encoding="utf-8") == "旧内容"
                      for p in archive_files(task_id, "旧.txt")))

        remote_delete("墓碑B/新.txt", "新内容", time.time() - 10)
        run_and_wait(task_id)
        check("4c 远端删除后本地又改过 → 保留本地并写回，记冲突",
              (local_root / "墓碑B" / "新.txt").is_file()
              and bool(wait_until(lambda: (remote_root / "墓碑B" / "新.txt").is_file(), 10))
              and task_row(task_id)["stats"]["conflicts"] >= 1)
        archive_copy_on["on"] = False

        # ---------------------------------------------------------- 4d 子目录任务拼接墓碑键
        plan_root = tmp / "plan_local"
        plan_root.mkdir()
        (plan_root / "a.txt").write_text("子目录删除记忆", encoding="utf-8")
        plan_size = len((plan_root / "a.txt").read_bytes())
        plan_mtime = time.time() - 60
        os.utime(plan_root / "a.txt", ns=(int(plan_mtime * 1e9), int(plan_mtime * 1e9)))
        plan_task = {"id": "plan-sub", "share_id": share_id,
                     "remote_path": "sub", "local_path": str(plan_root),
                     "mode": "two-way"}
        plan_local = {"a.txt": {"path": "a.txt", "size": plan_size,
                                "mtime_ns": int(plan_mtime * 1e9), "hash": ""}}
        plan = engine._plan(plan_task, None, plan_root, plan_local, {}, {}, True,
                            {"sub/a.txt": {"at": int(time.time()), "size": plan_size}})
        check("4d 子目录任务按 remote_path 拼接墓碑键命中 delete_local",
              len(plan) == 1 and plan[0].get("op") == "delete_local"
              and plan[0].get("rel") == "a.txt", str(plan))
        plan_loose = engine._plan(plan_task, None, plan_root, plan_local, {}, {}, True,
                                  {"a.txt": {"at": int(time.time()), "size": plan_size}})
        check("4d 子目录任务不再用本地相对路径取墓碑",
              len(plan_loose) == 1 and plan_loose[0].get("op") == "push", str(plan_loose))

        # ---------------------------------------------------------- 5 只拉取
        pull_local = tmp / "local_pull"
        pull_local.mkdir()
        pull_remote = remote_root / "pullsub"
        pull_remote.mkdir()
        pull_task = store.add(name="只拉取", local_path=str(pull_local),
                              peer_id="p1", share_id=share_id,
                              peer_name="假节点", share_name="共享",
                              remote_path="pullsub", mode="pull")
        pull_id = str(pull_task["id"])
        (pull_remote / "拉取.txt").write_text("远端一", encoding="utf-8")
        check("5 只拉取：远端新建拉回本地",
              bool(run_and_wait(pull_id)) and bool(wait_until(
                  lambda: (pull_local / "拉取.txt").is_file()
                  and (pull_local / "拉取.txt").read_text(encoding="utf-8") == "远端一", 10)))
        (pull_local / "拉取.txt").write_text("本地改动", encoding="utf-8")
        (pull_local / "本地新.txt").write_text("不上传", encoding="utf-8")
        run_and_wait(pull_id)
        check("5 只拉取：本地改动不上传",
              (pull_remote / "拉取.txt").read_text(encoding="utf-8") == "远端一"
              and not (pull_remote / "本地新.txt").exists())
        (pull_remote / "拉取.txt").write_text("远端二", encoding="utf-8")
        run_and_wait(pull_id)
        check("5 只拉取：远端更新继续拉取",
              bool(wait_until(lambda: (pull_local / "拉取.txt").read_text(
                  encoding="utf-8") == "远端二", 10)),
              f"err={task_row(pull_id).get('error')} state={task_row(pull_id).get('state')}")

        # ---------------------------------------------------------- 6 上传续传
        big_up = bytes(range(256)) * (10 * 1024)             # 2.5 MiB
        (local_root / "续传上.bin").write_bytes(big_up)
        ctl.reset()
        ctl.upload_mode = "once"
        check("6 上传中断：运行完成", run_and_wait(task_id))
        row = task_row(task_id)
        part = remote_root / "续传上.bin.mozu-part"
        part_size = part.stat().st_size if part.is_file() else 0
        check("6 上传中断：任务 retrying、error 有原因、保留分片",
              row.get("state") == "retrying" and bool(row.get("error"))
              and part_size > 0 and part_size < len(big_up),
              f"state={row.get('state')} part={part_size}")
        record = xfer_record(task_id, "续传上.bin")
        local_mtime = (local_root / "续传上.bin").stat().st_mtime_ns
        check("6 上传中断：xfer 记录存在",
              bool(record) and record.get("dir") == "up"
              and int(record.get("size") or 0) == len(big_up)
              and str(record.get("sha256") or "") in ("", "x")
              and (len(str(record.get("sha256") or "")) == 64
                   or int(record.get("mtime_ns") or 0) == local_mtime)
              and int(record.get("attempts") or 0) >= 1, str(record)[:200])
        resume_from = part_size
        # 换一个引擎实例模拟进程重启，续传状态只能来自磁盘
        engine = make_engine()
        ctl.reset()
        check("6 上传续传：运行完成", run_and_wait(task_id))
        check("6 上传续传：从远端分片偏移继续",
              bool(ctl.upload_offsets) and ctl.upload_offsets[0] == resume_from
              and resume_from > 0,
              f"resume_from={resume_from} first={ctl.upload_offsets[:2]}")
        target_up = remote_root / "续传上.bin"
        check("6 上传续传：内容正确、无残留分片",
              target_up.is_file() and target_up.read_bytes() == big_up
              and not part.exists(),
              f"size={target_up.stat().st_size if target_up.is_file() else -1}")
        check("6 上传续传：任务回 idle、记录清除",
              task_row(task_id).get("state") == "idle"
              and not xfer_record(task_id, "续传上.bin"))

        # ---------------------------------------------------------- 7 下载续传
        big_down = bytes(range(256)) * (10 * 1024 + 7)       # 2.5 MiB +
        (remote_root / "续传下.bin").write_bytes(big_down)
        ctl.reset()
        ctl.download_mode = "once"
        check("7 下载中断：运行完成", run_and_wait(task_id))
        row = task_row(task_id)
        local_part = local_root / "续传下.bin.mozu-part"
        part_size = local_part.stat().st_size if local_part.is_file() else 0
        check("7 下载中断：任务 retrying、本地保留分片",
              row.get("state") == "retrying" and 0 < part_size < len(big_down),
              f"state={row.get('state')} part={part_size} err={row.get('error')}")
        record = xfer_record(task_id, "续传下.bin")
        check("7 下载中断：xfer 记录指向 down",
              bool(record) and record.get("dir") == "down"
              and int(record.get("size") or 0) == len(big_down),
              str(record)[:200])
        resume_from = part_size
        engine = make_engine()
        ctl.reset()
        check("7 下载续传：运行完成", run_and_wait(task_id))
        check("7 下载续传：从本地分片偏移继续",
              bool(ctl.download_offsets)
              and ctl.download_offsets[0] == resume_from and resume_from > 0,
              f"resume_from={resume_from} first={ctl.download_offsets[:2]}")
        local_down = local_root / "续传下.bin"
        check("7 下载续传：内容正确、无残留分片",
              local_down.is_file() and local_down.read_bytes() == big_down
              and not local_part.exists(),
              f"size={local_down.stat().st_size if local_down.is_file() else -1}")
        check("7 下载续传：任务回 idle、记录清除",
              task_row(task_id).get("state") == "idle"
              and not xfer_record(task_id, "续传下.bin"))

        # ---------------------------------------------------------- 7.5 校验不一致
        up_old = bytes(range(256)) * (10 * 1024)
        up_new = b"changed-local-content" * 1024
        (local_root / "校验上.bin").write_bytes(up_old)
        ctl.reset()
        ctl.upload_mode = "once"
        run_and_wait(task_id)
        check("7.5 上传：制造分片后改本地内容",
              (remote_root / "校验上.bin.mozu-part").is_file())
        (local_root / "校验上.bin").write_bytes(up_new)
        engine = make_engine()
        ctl.reset()
        run_and_wait(task_id)
        check("7.5 上传校验不一致：从头重传、内容正确",
              bool(ctl.upload_offsets) and ctl.upload_offsets[0] == 0
              and (remote_root / "校验上.bin").read_bytes() == up_new,
              f"offsets={ctl.upload_offsets[:2]}")

        down_old = bytes(range(256)) * (10 * 1024)
        down_new = b"remote-changed-content" * 2048
        (remote_root / "校验下.bin").write_bytes(down_old)
        ctl.reset()
        ctl.download_mode = "once"
        run_and_wait(task_id)
        check("7.5 下载：制造分片后改远端内容",
              (local_root / "校验下.bin.mozu-part").is_file())
        (remote_root / "校验下.bin").write_bytes(down_new)
        engine = make_engine()
        ctl.reset()
        run_and_wait(task_id)
        check("7.5 下载校验不一致：截断重来、内容正确",
              bool(ctl.download_offsets) and ctl.download_offsets[0] == 0
              and (local_root / "校验下.bin").read_bytes() == down_new,
              f"offsets={ctl.download_offsets[:2]}")

        # ---------------------------------------------------------- 8 重试上限
        retry_content = b"retry-content" * (CHUNK // 13 + 100)
        (local_root / "重试.bin").write_bytes(retry_content)
        ctl.reset()
        ctl.upload_mode = "always"
        states = []
        for _ in range(5):
            run_and_wait(task_id)
            states.append(str(task_row(task_id).get("state") or ""))
        row = task_row(task_id)
        record = xfer_record(task_id, "重试.bin")
        check("8 连续失败：前四次 retrying、第五次 error",
              states[:4] == ["retrying"] * 4 and states[4] == "error"
              and bool(row.get("error"))
              and int(record.get("attempts") or 0) >= 5,
              f"states={states} attempts={record.get('attempts')} err={row.get('error')}")
        check("8 失败保留分片记录（不丢进度）", bool(record)
              and int(record.get("size") or 0) == len(retry_content))
        ctl.reset()
        check("8 恢复后成功",
              run_and_wait(task_id)
              and (remote_root / "重试.bin").read_bytes() == retry_content
              and task_row(task_id).get("state") == "idle")

        # ---------------------------------------------------------- 9 离线等待
        peer_state["peer"].stop()
        engine.start()
        ok = wait_until(lambda: task_row(task_id).get("state") == "waiting", 30)
        row = task_row(task_id)
        check("9 peer 离线：state=waiting、error 为空、next_try 在未来",
              ok and row.get("error") == "" and bool(row.get("waiting_reason"))
              and float(row.get("next_try") or 0) > time.time(),
              f"state={row.get('state')} reason={row.get('waiting_reason')} "
              f"next_try={row.get('next_try')}")
        (remote_root / "恢复.txt").write_text("恢复内容", encoding="utf-8")
        next_try = float(row.get("next_try") or 0)
        peer_state["peer"] = make_peer()
        peer_state["peer"].start()
        engine.run_now(task_id)                    # 绕过 next_try 立即跑
        ok = wait_until(lambda: (local_root / "恢复.txt").is_file()
                        and (local_root / "恢复.txt").read_text(
                            encoding="utf-8") == "恢复内容"
                        and task_row(task_id).get("state") == "idle", 40)
        row = task_row(task_id)
        check("9 重启后 run_now 恢复并追平", bool(ok), str(row)[:200])
        check("9 恢复后 waiting_reason 清空、next_try 归零",
              row.get("waiting_reason") == "" and float(row.get("next_try") or 0) == 0)
        check("9 run_now 绕过 next_try 立即执行", time.time() < next_try,
              f"now={time.time():.1f} next_try={next_try:.1f}")
        engine.stop()

        # ---------------------------------------------------------- 9b 连接失败
        ctl.reset()
        ctl.factory_fail = True
        before = float(task_row(task_id).get("last_run") or 0)
        engine.run_now(task_id)
        ok = wait_until(lambda: (task_row(task_id).get("state") == "waiting"
                                 and float(task_row(task_id).get("last_run") or 0)
                                 > before), 20)
        row = task_row(task_id)
        check("9b 连接失败：state=waiting、error 为空、原因可见",
              bool(ok) and row.get("error") == ""
              and "连接" in str(row.get("waiting_reason")), str(row)[:160])
        ctl.factory_fail = False
        check("9b 连接恢复后回 idle",
              run_and_wait(task_id) and task_row(task_id).get("state") == "idle")

        # ---------------------------------------------------------- 10 大目录清单
        def fetch_all_pages(probe, share, path="", sig="", limit=2000):
            rows = []
            cursor = 0
            pages = 0
            guard = 0
            while True:
                guard += 1
                if guard > 200:
                    return rows, sig, pages
                reply = probe.manifest_page(share, path, cursor=cursor, sig=sig,
                                            limit=limit)
                if reply.get("reset"):
                    return None, str(reply.get("sig") or sig), pages
                for item in reply.get("entries") or []:
                    rows.append((str(item.get("path") or ""),
                                 bool(item.get("dir")),
                                 int(item.get("size") or 0),
                                 int(item.get("mtime_ns") or 0)))
                pages += 1
                nxt = int(reply.get("next") or 0)
                if not nxt:
                    return rows, str(reply.get("sig") or sig), pages
                cursor = nxt

        BIG = 25000
        big_remote = tmp / "big_remote"
        big_remote.mkdir()
        big_share = share_store.add("大目录", str(big_remote), "write")
        big_share_id = str(big_share["id"])
        for i in range(BIG):
            (big_remote / f"f{i:05d}.txt").write_bytes(b"x")
        big_local = tmp / "big_local"
        big_local.mkdir()
        big_task = store.add(name="大目录同步", local_path=str(big_local),
                             peer_id="p1", share_id=big_share_id,
                             peer_name="假节点", share_name="大目录", mode="pull")
        big_id = str(big_task["id"])
        probe_big = FileshareClient(peers()[0], opener)
        try:
            t0 = time.perf_counter()
            sig1, count1 = probe_big.manifest_sig(big_share_id, "")
            build_s = time.perf_counter() - t0
            check("10 manifest_sig：25000 条完整（旧 manifest 上限 2 万）",
                  count1 == BIG, f"count={count1} build={build_s:.2f}s")
            t0 = time.perf_counter()
            rows, sig_page, pages = fetch_all_pages(probe_big, big_share_id,
                                                    sig=sig1, limit=2000)
            fetch_s = time.perf_counter() - t0
            paths = [row[0] for row in rows or []]
            expected = [f"f{i:05d}.txt" for i in range(BIG)]
            check("10 manifest_page：分页拼接与完整清单一致",
                  rows is not None and len(paths) == BIG
                  and len(set(paths)) == BIG and sorted(paths) == expected,
                  f"rows={len(paths)} pages={pages} fetch={fetch_s:.2f}s")
            sig2, count2 = probe_big.manifest_sig(big_share_id, "")
            check("10 manifest_sig：无变化时签名稳定",
                  sig2 == sig1 and count2 == count1)
            (big_remote / "dirprobe" / "空子目录").mkdir(parents=True)
            sig3, count3 = probe_big.manifest_sig(big_share_id, "dirprobe")
            dir_rows, _s, _p = fetch_all_pages(probe_big, big_share_id, "dirprobe",
                                               sig=sig3, limit=100)
            check("10 manifest：空目录作为 dir 条目出现",
                  count3 == 1 and bool(dir_rows) and dir_rows[0][1] is True
                  and dir_rows[0][0] == "空子目录")
            cache = fileshare_protocol._MANIFEST_CACHE.get((big_share_id, ""))
            if cache:
                mem = (sys.getsizeof(cache["entries"])
                       + sum(sys.getsizeof(item) + sys.getsizeof(item[0])
                             for item in cache["entries"]))
            else:
                mem = 0

            ctl.reset()
            t0 = time.perf_counter()
            check("10 大目录：首轮全量拉取完成",
                  run_and_wait(big_id, timeout=180))
            pull_s = time.perf_counter() - t0
            for _ in range(100):
                if (big_local / "f00000.txt").is_file():
                    break
                time.sleep(0.1)
            local_count = sum(1 for item in os.scandir(big_local) if item.is_file())
            check("10 大目录：25000 个文件全部落盘（未截断）",
                  local_count == BIG, f"local={local_count} pull={pull_s:.2f}s "
                  f"cache~{mem / 1024 / 1024:.1f}MB")
            check("10 大目录：首轮拉取不调 sha256",
                  ctl.sha256_calls == 0, f"sha256={ctl.sha256_calls}")

            ctl.reset()
            check("10 大目录：第二轮复用清单（sig 相同不分页）",
                  run_and_wait(big_id, timeout=60)
                  and ctl.page_calls == 0 and ctl.sig_calls >= 1,
                  f"sig={ctl.sig_calls} page={ctl.page_calls}")
            check("10 调度：规模阈值档位",
                  fileshare_sync.gap_for_count(4000) == 5.0
                  and fileshare_sync.gap_for_count(25000) == 30.0
                  and fileshare_sync.gap_for_count(120000) == 60.0)
            check("10 调度：大任务命中 30 s 间隔",
                  int(engine._scale.get(big_id, 0)) == BIG
                  and engine._task_gap(big_id) == 30.0,
                  f"scale={engine._scale.get(big_id)}")

            # 分页中途共享被改 → reset 后从头重拉
            sig_now, _count = probe_big.manifest_sig(big_share_id, "")
            first = probe_big.manifest_page(big_share_id, "", cursor=0,
                                            sig=sig_now, limit=3000)
            probe_big.write(big_share_id, "reset-新增.txt", 0, 1, b"r")
            second = probe_big.manifest_page(big_share_id, "",
                                             cursor=int(first.get("next") or 0),
                                             sig=sig_now, limit=3000)
            check("10 manifest_page：翻页期间变更返回 reset",
                  bool(second.get("reset")) and bool(second.get("sig")))
            reset_sig = str(second.get("sig") or "")
            rows2, _fsig, _pages = fetch_all_pages(probe_big, big_share_id,
                                                   sig=reset_sig, limit=3000)
            reset_paths = {row[0] for row in rows2 or []}
            check("10 manifest_page：reset 后从头部重拉一致",
                  rows2 is not None and "reset-新增.txt" in reset_paths
                  and len(reset_paths) == BIG + 3,
                  f"count={len(reset_paths)}")

            store.update(big_id, last_run=time.time())
            t0 = time.perf_counter()
            engine.run_now(big_id)
            ok = wait_until(lambda: (big_local / "reset-新增.txt").is_file()
                            and (big_local / "reset-新增.txt").read_bytes() == b"r"
                            and task_row(big_id).get("state") == "idle", 30)
            elapsed = time.perf_counter() - t0
            check("10 run_now：大目录任务立即执行",
                  bool(ok) and elapsed < 10
                  and task_row(big_id).get("state") == "idle",
                  f"elapsed={elapsed:.2f}s")
            probe_big.delete(big_share_id, "reset-新增.txt")
            sig_del, count_del = probe_big.manifest_sig(big_share_id, "")
            check("10 manifest_sig：删除文件后签名改变",
                  sig_del != reset_sig and count_del == BIG + 2,
                  f"count={count_del}")
        finally:
            probe_big.close()

        # ---------------------------------------------------------- 11 懒哈希
        real_hash_file = fileshare_sync._hash_file
        hash_calls = {"n": 0}

        def counting_hash_file(path):
            hash_calls["n"] += 1
            return real_hash_file(path)

        fileshare_sync._hash_file = counting_hash_file
        try:
            lazy_remote = tmp / "lazy_remote"
            lazy_remote.mkdir()
            lazy_share = share_store.add("懒哈希", str(lazy_remote), "write")
            lazy_share_id = str(lazy_share["id"])
            lazy_local = tmp / "lazy_local"
            lazy_local.mkdir()
            lazy_task = store.add(name="懒哈希", local_path=str(lazy_local),
                                  peer_id="p1", share_id=lazy_share_id,
                                  peer_name="假节点", share_name="懒哈希")
            lazy_id = str(lazy_task["id"])
            stamp = time.time() - 3600

            def make_pair(name, data, local_ns, remote_ns):
                lp = lazy_local / name
                rp = lazy_remote / name
                lp.write_bytes(data)
                rp.write_bytes(data)
                os.utime(lp, ns=(local_ns, local_ns))
                os.utime(rp, ns=(remote_ns, remote_ns))

            for i in range(3000):
                make_pair(f"same{i:04d}.txt", f"same-{i}".encode(),
                          int((stamp + i) * 1e9), int((stamp + i) * 1e9))
            ctl.reset()
            hash_calls["n"] = 0
            check("11 同 size+mtime 3000 文件：adopt 不哈希",
                  run_and_wait(lazy_id, timeout=120) and ctl.sha256_calls == 0
                  and hash_calls["n"] == 0
                  and task_row(lazy_id).get("state") == "idle",
                  f"sha256={ctl.sha256_calls} local_hash={hash_calls['n']}")

            for i in range(1000):
                make_pair(f"mtime{i:04d}.txt", b"mtime-same", 
                          int((stamp + 2000 + i) * 1e9),
                          int((stamp + 4000 + i) * 1e9))
            ctl.reset()
            hash_calls["n"] = 0
            run_and_wait(lazy_id, timeout=120)
            check("11 同 size 不同 mtime 1000 文件：两侧各哈希一次后 adopt",
                  ctl.sha256_calls == 1000 and hash_calls["n"] == 1000
                  and task_row(lazy_id).get("state") == "idle",
                  f"remote_sha256={ctl.sha256_calls} local_hash={hash_calls['n']}")

            for i in range(3):
                name = f"按{ i }.txt"
                old = f"size-diff-{i}".encode()
                new = (f"size-diff-new-{i}-longer").encode()
                lp, rp = lazy_local / name, lazy_remote / name
                lp.write_bytes(old)
                rp.write_bytes(new)
                os.utime(lp, ns=(int((stamp + 100) * 1e9),) * 2)
                os.utime(rp, ns=(int((stamp + 200) * 1e9),) * 2)
            ctl.reset()
            hash_calls["n"] = 0
            run_and_wait(lazy_id, timeout=60)
            conflicts = [p.name for p in lazy_local.iterdir()
                         if ".conflict-" in p.name]
            remote_conflicts = [p.name for p in lazy_remote.iterdir()
                                if ".conflict-" in p.name]
            check("11 size 不同：直接冲突、不哈希、无静默覆盖",
                  ctl.sha256_calls == 0 and hash_calls["n"] == 0
                  and len(conflicts) == 3 and len(remote_conflicts) == 3
                  and task_row(lazy_id).get("state") == "idle",
                  f"sha256={ctl.sha256_calls} conflicts={len(conflicts)}")

            changed = lazy_remote / "mtime0000.txt"
            base_local = (lazy_local / "mtime0000.txt").read_bytes()
            changed.write_bytes(b"remote-changed-content")
            ctl.reset()
            hash_calls["n"] = 0
            run_and_wait(lazy_id, timeout=60)
            check("11 第二轮只对变化文件哈希（远端 sha256 == 1）",
                  ctl.sha256_calls == 1 and hash_calls["n"] == 0
                  and (lazy_local / "mtime0000.txt").read_bytes()
                  == b"remote-changed-content"
                  and base_local == b"mtime-same",
                  f"sha256={ctl.sha256_calls} local_hash={hash_calls['n']}")
            # 变化侧哈希与 base 比较：内容回基准就不传
            back = lazy_remote / "mtime0001.txt"
            original = (lazy_local / "mtime0001.txt").read_bytes()
            back.write_bytes(original)
            ctl.reset()
            hash_calls["n"] = 0
            run_and_wait(lazy_id, timeout=60)
            check("11 变化侧哈希后与 base 比较：内容回基准不传输",
                  ctl.sha256_calls == 1 and hash_calls["n"] == 0
                  and (lazy_local / "mtime0001.txt").read_bytes() == original
                  and task_row(lazy_id).get("state") == "idle",
                  f"sha256={ctl.sha256_calls} local_hash={hash_calls['n']}")
            ctl.reset()
            hash_calls["n"] = 0
            run_and_wait(lazy_id, timeout=60)
            check("11 回基准后快路径命中：下一轮不再哈希",
                  ctl.sha256_calls == 0 and hash_calls["n"] == 0,
                  f"sha256={ctl.sha256_calls} local_hash={hash_calls['n']}")
        finally:
            fileshare_sync._hash_file = real_hash_file

        # ---------------------------------------------------------- 13 .sync 元数据排除
        meta_remote = tmp / "meta_remote"
        meta_remote.mkdir()
        meta_share = share_store.add("元数据排除", str(meta_remote), "write")
        meta_share_id = str(meta_share["id"])
        meta_local = tmp / "meta_local"
        meta_local.mkdir()
        (meta_local / "normal.txt").write_bytes(b"user-data")
        (meta_local / ".sync").mkdir()
        (meta_local / ".sync" / "local-meta.txt").write_bytes(b"resilio-meta")
        meta_task = store.add(name="元数据排除", local_path=str(meta_local),
                              peer_id="p1", share_id=meta_share_id,
                              peer_name="假节点", share_name="元数据排除", mode="both")
        meta_id = str(meta_task["id"])
        run_and_wait(meta_id, timeout=60)
        check("13 .sync 目录不参与同步",
              (meta_remote / "normal.txt").exists()
              and not (meta_remote / ".sync").exists()
              and (meta_local / ".sync" / "local-meta.txt").exists(),
              f"remote_sync_exists={(meta_remote / '.sync').exists()} "
              f"state={task_row(meta_id).get('state')}")

        # ---------------------------------------------------------- 14 切根保护
        switch_remote = tmp / "switch_remote"
        switch_remote.mkdir()
        switch_share = share_store.add("切根保护", str(switch_remote), "write")
        switch_local = tmp / "switch_local"
        switch_local.mkdir()
        switch_file = switch_local / "本地保留.bin"
        switch_file.write_bytes(b"keep-local")
        switch_propagate = switch_local / "传播.bin"
        switch_propagate.write_bytes(b"propagate")
        switch_task = store.add(name="切根保护", local_path=str(switch_local),
                                peer_id="p1", share_id=str(switch_share["id"]),
                                peer_name="假节点", share_name="切根保护",
                                mode="both")
        switch_id = str(switch_task["id"])
        switch_base = state_dir / "fileshare" / "sync" / f"{switch_id}.json"

        def switch_stats() -> dict:
            return dict(task_row(switch_id).get("stats") or {})

        def switch_stale() -> list[str]:
            return list(task_row(switch_id).get("stale") or ())

        def switch_base_has(rel: str) -> bool:
            try:
                raw = json.loads(switch_base.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                return False
            return rel in raw

        ctl.root, ctl.root_mode = "root-a", "fresh"
        check("14 切根：首轮推送并记录 root",
              run_and_wait(switch_id, timeout=60)
              and (switch_remote / "本地保留.bin").is_file()
              and (switch_remote / "传播.bin").is_file()
              and task_row(switch_id).get("remote_root") == "root-a",
              str(task_row(switch_id).get("remote_root")))

        (switch_remote / "本地保留.bin").unlink()
        before = switch_stats()
        ctl.root, ctl.root_mode = "root-b", "carry"
        check("14 切根 carry：本地不删且重新推送",
              run_and_wait(switch_id, timeout=60)
              and switch_file.is_file()
              and (switch_remote / "本地保留.bin").is_file()
              and switch_stats()["bytes_out"] > before["bytes_out"]
              and switch_stats()["deletes"] == before["deletes"],
              str(switch_stats()))

        (switch_remote / "本地保留.bin").unlink()
        before = switch_stats()
        ctl.root, ctl.root_mode = "root-c", "fresh"
        check("14 切根 fresh：第一轮标记 stale、不删不推",
              run_and_wait(switch_id, timeout=60)
              and switch_file.is_file()
              and not (switch_remote / "本地保留.bin").exists()
              and switch_stats()["bytes_out"] == before["bytes_out"]
              and switch_stats()["deletes"] == before["deletes"]
              and "本地保留.bin" in switch_stale(),
              f"stats={switch_stats()} stale={switch_stale()}")

        before = switch_stats()
        check("14 切根 fresh：第二轮仍不推不删",
              run_and_wait(switch_id, timeout=60)
              and switch_file.is_file()
              and not (switch_remote / "本地保留.bin").exists()
              and switch_stats()["bytes_out"] == before["bytes_out"]
              and switch_stats()["deletes"] == before["deletes"]
              and "本地保留.bin" in switch_stale(),
              f"stats={switch_stats()} stale={switch_stale()}")

        shutil.copy2(switch_file, switch_remote / "本地保留.bin")
        check("14 stale 解冻：远端出现同名文件后恢复同步",
              run_and_wait(switch_id, timeout=60)
              and (switch_remote / "本地保留.bin").is_file()
              and "本地保留.bin" not in switch_stale(),
              f"stale={switch_stale()}")

        (switch_remote / "本地保留.bin").unlink()
        before = switch_stats()
        ctl.root, ctl.root_mode = "root-d", ""
        check("14 root_mode 缺失：按 fresh 标记 stale",
              run_and_wait(switch_id, timeout=60)
              and switch_file.is_file()
              and not (switch_remote / "本地保留.bin").exists()
              and switch_stats()["bytes_out"] == before["bytes_out"]
              and switch_stats()["deletes"] == before["deletes"]
              and "本地保留.bin" in switch_stale(),
              f"stats={switch_stats()} stale={switch_stale()}")

        before = switch_stats()
        check("14 root_mode 缺失：第二轮仍不推",
              run_and_wait(switch_id, timeout=60)
              and switch_file.is_file()
              and not (switch_remote / "本地保留.bin").exists()
              and switch_stats()["bytes_out"] == before["bytes_out"]
              and switch_stats()["deletes"] == before["deletes"],
              str(switch_stats()))

        (switch_remote / "传播.bin").unlink()
        before = switch_stats()
        check("14 root 未变：删除仍传播到本地",
              run_and_wait(switch_id, timeout=60)
              and not switch_propagate.exists()
              and switch_stats()["deletes"] == before["deletes"] + 1
              and task_row(switch_id).get("remote_root") == "root-d",
              str(switch_stats()))

        switch_propagate.write_bytes(b"old-peer")
        ctl.root, ctl.root_mode = "", ""
        check("14 root 缺失：建立基线并推送",
              run_and_wait(switch_id, timeout=60)
              and (switch_remote / "传播.bin").is_file()
              and switch_base_has("传播.bin"),
              str(task_row(switch_id).get("remote_root")))

        (switch_remote / "传播.bin").unlink()
        before = switch_stats()
        check("14 root 缺失：仍按 delete_local 删除本地",
              run_and_wait(switch_id, timeout=60)
              and not switch_propagate.exists()
              and switch_stats()["deletes"] == before["deletes"] + 1,
              str(switch_stats()))

        pull_remote = tmp / "pull_switch_remote"
        pull_remote.mkdir()
        pull_share = share_store.add("只拉取切根", str(pull_remote), "write")
        (pull_remote / "拉取.bin").write_bytes(b"pull-only")
        pull_local = tmp / "pull_switch_local"
        pull_local.mkdir()
        pull_task = store.add(name="只拉取切根", local_path=str(pull_local),
                              peer_id="p1", share_id=str(pull_share["id"]),
                              peer_name="假节点", share_name="只拉取切根",
                              mode="pull")
        pull_id = str(pull_task["id"])

        def pull_stats() -> dict:
            return dict(task_row(pull_id).get("stats") or {})

        ctl.root, ctl.root_mode = "pull-root-a", "fresh"
        check("14 只拉取：首轮下拉",
              run_and_wait(pull_id, timeout=60)
              and (pull_local / "拉取.bin").is_file()
              and task_row(pull_id).get("remote_root") == "pull-root-a",
              str(task_row(pull_id).get("remote_root")))

        (pull_remote / "拉取.bin").unlink()
        before = pull_stats()
        ctl.root, ctl.root_mode = "pull-root-b", "carry"
        check("14 只拉取 carry：本地保留并标记 stale",
              run_and_wait(pull_id, timeout=60)
              and (pull_local / "拉取.bin").is_file()
              and pull_stats()["deletes"] == before["deletes"]
              and pull_stats()["bytes_out"] == before["bytes_out"]
              and "拉取.bin" in list(task_row(pull_id).get("stale") or ()),
              f"stats={pull_stats()} stale={task_row(pull_id).get('stale')}")

        check("14 只拉取 carry：第二轮仍不删",
              run_and_wait(pull_id, timeout=60)
              and (pull_local / "拉取.bin").is_file()
              and pull_stats()["deletes"] == before["deletes"],
              str(pull_stats()))

        # ---------------------------------------------------------- 12 协议增量
        probe = FileshareClient(peers()[0], opener)
        try:
            (remote_root / ".sync").mkdir(exist_ok=True)
            (remote_root / ".sync" / "probe-meta.txt").write_bytes(b"mm")
            sig_meta, _count_meta = probe.manifest_sig(share_id, "")
            all_rows, _s2, _p2 = fetch_all_pages(probe, share_id, sig=sig_meta,
                                                 limit=2000)
            check("12 manifest_page：排除 .sync 元数据",
                  bool(all_rows)
                  and not any(row[0].startswith(".sync") for row in all_rows))
            probe.write(share_id, "探测分片.bin", 0, 100, b"x" * 10)
            check("12 protocol part：返回分片偏移 10",
                  probe.part(share_id, "探测分片.bin") == 10,
                  str(probe.part(share_id, "探测分片.bin")))
            probe.write(share_id, "探测分片.bin", 10, 100, b"x" * 90)
            check("12 protocol part：完成后归零",
                  probe.part(share_id, "探测分片.bin") == 0)
            probe.write(share_id, "归档探测.txt", 0, 3, b"111")
            archive_calls.clear()
            probe.write(share_id, "归档探测.txt", 0, 3, b"222")      # 覆盖已有
            check("12 protocol archive：覆盖前回调",
                  (share_id, "归档探测.txt") in archive_calls, str(archive_calls))
            archive_calls.clear()
            probe.delete(share_id, "归档探测.txt")
            check("12 protocol archive：删除前回调",
                  (share_id, "归档探测.txt") in archive_calls, str(archive_calls))
            check("12 protocol part：没有分片返回 0",
                  probe.part(share_id, "无分片文件.bin") == 0)
            probe.write(share_id, "归档异常.txt", 0, 3, b"111")
            archive_calls.clear()
            swallowed = True
            try:
                probe.write(share_id, "归档异常.txt", 0, 3, b"222")
            except Exception:                            # noqa: BLE001
                swallowed = False
            check("12 protocol archive：回调异常被吞掉",
                  swallowed
                  and (remote_root / "归档异常.txt").read_bytes() == b"222")
            probe.write(share_id, "移动源.txt", 0, 3, b"aaa")
            probe.write(share_id, "移动目标.txt", 0, 3, b"bbb")
            archive_calls.clear()
            probe.move(share_id, "移动源.txt", "移动目标.txt")        # 覆盖已有
            check("12 protocol archive：MOVE 覆盖前回调",
                  (share_id, "移动目标.txt") in archive_calls, str(archive_calls))
        finally:
            probe.close()
    except Exception as exc:                             # noqa: BLE001
        check("用例未抛异常", False, f"{type(exc).__name__}: {exc}")
    finally:
        engine.stop()
        if peer_state["peer"] is not None:
            peer_state["peer"].stop()
    print(f"\n{len(CHECKS)} PASS / {len(FAILS)} FAIL")
    if FAILS:
        print("失败项：" + "；".join(FAILS))
    print(f"临时目录：{tmp}")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    raise SystemExit(main())
