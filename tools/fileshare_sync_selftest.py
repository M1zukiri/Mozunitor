#!/usr/bin/env python3
"""文件共享阶段二同步引擎自测：假 peer + 临时目录，不碰真实 ``.state``、不联网。

用法::

    python tools/fileshare_sync_selftest.py

覆盖：本地/远端新建、双侧修改冲突副本、删除传播与归档、只拉取模式、
设备离线与重启追平、任务校验；全部用例自动等待。全 PASS 返回 0。
"""
from __future__ import annotations

import json
import os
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

from mozunitor.fileshare.protocol import FileshareClient, serve_connection
from mozunitor.fileshare.shares import ShareStore
from mozunitor.fileshare.sync import SyncEngine, SyncError, SyncStore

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


class FakePeer:
    """一条 TCP 监听 + ShareStore，模拟 mesh 隧道另一端的共享节点。"""

    def __init__(self, store: ShareStore, node: dict):
        self.store = store
        self.node = node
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
                             node=self.node, timeout=10.0)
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
    peer_state = {"peer": None}

    def make_peer() -> FakePeer:
        return FakePeer(share_store, {"id": "p1", "name": "假节点"})

    peer_state["peer"] = make_peer()
    peer_state["peer"].start()

    def peers() -> list[dict]:
        peer = peer_state["peer"]
        return [{"id": "p1", "name": "假节点", "online": bool(peer and peer.running),
                 "fileshare": True, "port": peer.port if peer else 0}]

    def client_factory(row: dict) -> FileshareClient:
        return FileshareClient(row, lambda item: socket.create_connection(
            ("127.0.0.1", int(item["port"])), timeout=8.0))

    state_dir = tmp / "state"
    store = SyncStore(tmp / "sync.json")
    engine = SyncEngine(state_dir=state_dir, store=store,
                        client_factory=client_factory, peers=peers)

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
        check("status：progress 字段齐全",
              set(progress) == {"running", "phase", "done", "total", "bytes",
                                "speed_bps"} and progress["running"] is False
              and float(row.get("last_ok") or 0) > 0, str(progress))
        check("status：error 为空、stats 记录",
              row.get("error") == "" and row["stats"]["files"] >= 1
              and row["stats"]["bytes_out"] > 0, str(row.get("stats")))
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
            copy = locals_[0]
            remote_copy = remote_root / copy.name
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
                  encoding="utf-8") == "远端二", 10)))

        # ---------------------------------------------------------- 6 离线/重启
        peer_state["peer"].stop()
        engine.start()
        check("6 peer 离线 → 任务记 error 且引擎存活",
              bool(wait_until(lambda: bool(task_row(task_id).get("error")), 30))
              and isinstance(engine.status(), list))
        (remote_root / "恢复.txt").write_text("恢复内容", encoding="utf-8")
        peer_state["peer"] = make_peer()
        peer_state["peer"].start()
        check("6 peer 重启 → 自动恢复并追平",
              bool(wait_until(lambda: (local_root / "恢复.txt").is_file()
                              and (local_root / "恢复.txt").read_text(
                                  encoding="utf-8") == "恢复内容", 40)))
        check("6 恢复后 error 清空",
              bool(wait_until(lambda: task_row(task_id).get("error") == "", 20)))
        engine.stop()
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
