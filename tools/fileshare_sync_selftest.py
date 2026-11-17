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
from mozunitor.fileshare.shares import ShareStore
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


class FlakyClient:
    """包装 FileshareClient：按 Ctl 在传输中途抛 OSError。"""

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

    def __init__(self, store: ShareStore, node: dict, archive=None):
        self.store = store
        self.node = node
        self.archive = archive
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
                             node=self.node, archive=self.archive, timeout=10.0)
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

    def remember_archive(share: dict, rel: str) -> None:
        archive_calls.append((str((share or {}).get("id") or ""), str(rel)))
        if str(rel) == "归档异常.txt":
            raise RuntimeError("模拟共享归档失败")

    peer_state = {"peer": None}

    def make_peer() -> FakePeer:
        return FakePeer(share_store, {"id": "p1", "name": "假节点"},
                        archive=remember_archive)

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

    state_dir = tmp / "state"
    store = SyncStore(tmp / "sync.json")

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
        check("6 上传中断：xfer 记录存在",
              bool(record) and record.get("dir") == "up"
              and int(record.get("size") or 0) == len(big_up)
              and len(str(record.get("sha256") or "")) == 64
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
              f"state={row.get('state')} part={part_size}")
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
        retry_content = b"retry-content" * 100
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
              f"states={states} attempts={record.get('attempts')}")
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

        # ---------------------------------------------------------- 10 协议增量
        probe = FileshareClient(peers()[0], opener)
        try:
            probe.write(share_id, "探测分片.bin", 0, 100, b"x" * 10)
            check("10 protocol part：返回分片偏移 10",
                  probe.part(share_id, "探测分片.bin") == 10,
                  str(probe.part(share_id, "探测分片.bin")))
            probe.write(share_id, "探测分片.bin", 10, 100, b"x" * 90)
            check("10 protocol part：完成后归零",
                  probe.part(share_id, "探测分片.bin") == 0)
            probe.write(share_id, "归档探测.txt", 0, 3, b"111")
            archive_calls.clear()
            probe.write(share_id, "归档探测.txt", 0, 3, b"222")      # 覆盖已有
            check("10 protocol archive：覆盖前回调",
                  (share_id, "归档探测.txt") in archive_calls, str(archive_calls))
            archive_calls.clear()
            probe.delete(share_id, "归档探测.txt")
            check("10 protocol archive：删除前回调",
                  (share_id, "归档探测.txt") in archive_calls, str(archive_calls))
            check("10 protocol part：没有分片返回 0",
                  probe.part(share_id, "无分片文件.bin") == 0)
            probe.write(share_id, "归档异常.txt", 0, 3, b"111")
            archive_calls.clear()
            swallowed = True
            try:
                probe.write(share_id, "归档异常.txt", 0, 3, b"222")
            except Exception:                            # noqa: BLE001
                swallowed = False
            check("10 protocol archive：回调异常被吞掉",
                  swallowed
                  and (remote_root / "归档异常.txt").read_bytes() == b"222")
            probe.write(share_id, "移动源.txt", 0, 3, b"aaa")
            probe.write(share_id, "移动目标.txt", 0, 3, b"bbb")
            archive_calls.clear()
            probe.move(share_id, "移动源.txt", "移动目标.txt")        # 覆盖已有
            check("10 protocol archive：MOVE 覆盖前回调",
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
