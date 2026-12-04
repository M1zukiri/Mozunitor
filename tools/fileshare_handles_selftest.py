"""文件共享「句柄/占用/归档/暂停」自检。

覆盖：共享删除权限打开（Windows 上打开期间可改名）、占用退避不计失败、
同卷删除归档硬链接与边车时间、暂停注册表与对端暂停查询。
输出 ``PASS``/``FAIL`` 与末尾 ``N PASS / M FAIL``。
"""
from __future__ import annotations

import errno
import hashlib
import json
import os
import stat
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, OSError, ValueError):
    pass

from mozunitor.fileshare import protocol, snapshot  # noqa: E402
from mozunitor.fileshare.shares import ShareStore  # noqa: E402
from mozunitor.fileshare.sync import (  # noqa: E402
    SyncEngine, SyncStore, _clear_readonly, _hash_file, _is_busy_error,
    _open_shared_read)

PASSED = 0
FAILED = 0
SHARE_ID = "a1b2c3"


def check(name: str, ok: bool, detail: object = "") -> None:
    global PASSED, FAILED
    if ok:
        PASSED += 1
        print(f"PASS  {name}")
    else:
        FAILED += 1
        print(f"FAIL  {name}" + (f"  —— {detail}" if detail != "" else ""))


class PauseClient:
    def __init__(self, paused: bool = False):
        self.paused = paused
        self.probes = 0

    def sync_pause(self) -> bool:
        self.probes += 1
        return self.paused


class BusyClient(PauseClient):
    def __init__(self):
        super().__init__(False)
        self.writes = 0
        self.busy = True

    def write(self, share, path, offset, total, data) -> bool:
        self.writes += 1
        if self.busy:
            raise OSError(errno.EACCES, "sharing violation", None, 32)
        return True

    def stat(self, share, path) -> dict:
        return {}


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="mozu-handles-") as raw:
        tmp = Path(raw)
        state = tmp / "state"
        local = tmp / "local"
        local.mkdir()

        # ------------------------------------------------------ 共享删除权限打开
        sample = local / "sample.txt"
        sample.write_bytes(b"hello sharing")
        with _open_shared_read(sample) as handle:
            moved = local / "moved.txt"
            os.rename(sample, moved)
            payload = handle.read()
        check("A 打开期间文件可改名", payload == b"hello sharing" and moved.is_file())
        check("A 懒哈希与共享句柄一致",
              _hash_file(moved) == hashlib.sha256(b"hello sharing").hexdigest())

        # ------------------------------------------------------ 只读目标覆盖
        ro = local / "readonly.txt"
        ro.write_bytes(b"old")
        os.chmod(ro, stat.S_IREAD)
        _clear_readonly(ro)
        check("R 只读位可清除", bool(os.stat(ro).st_mode & stat.S_IWRITE))
        fresh = local / "readonly.new"
        fresh.write_bytes(b"new")
        os.replace(fresh, ro)
        check("R 只读目标可被替换", ro.read_bytes() == b"new")

        # ------------------------------------------------------ 占用退避
        busy = BusyClient()
        store = SyncStore(state / "sync.json")
        engine = SyncEngine(state_dir=state, store=store,
                            client_factory=lambda _peer: busy,
                            peers=lambda: [])
        task = store.add(name="t", local_path=str(local), peer_id="p1",
                         share_id="abc123", mode="both")
        tid = str(task["id"])
        target = local / "busy.txt"
        target.write_bytes(b"abc")
        digest = _hash_file(target)
        task = {"id": tid, "share_id": "abc123", "remote_path": ""}
        plan = [{"op": "push", "rel": "busy.txt",
                 "local": {"size": 3, "hash": digest,
                           "mtime_ns": os.stat(target).st_mtime_ns}}]
        xfer: dict = {}
        errors: list[str] = []
        stats = {"files": 0, "bytes_in": 0, "bytes_out": 0,
                 "conflicts": 0, "deletes": 0}
        engine._apply_plan(task, busy, local, {}, plan, stats, tid, errors, xfer)
        check("C WinError 32 不计任务失败", errors == [] and busy.writes == 1)
        check("C 写入 busy_until 退避", float(xfer["busy.txt"]["busy_until"]) > time.time())
        engine._apply_plan(task, busy, local, {}, plan, stats, tid, errors, xfer)
        check("C 退避期内跳过该文件", busy.writes == 1)
        busy.busy = False
        xfer["busy.txt"]["busy_until"] = 0.0
        engine._apply_plan(task, busy, local, {}, plan, stats, tid, errors, xfer)
        check("C 退避结束后重试成功", busy.writes == 2 and "busy.txt" not in xfer
              and stats["files"] == 1, (busy.writes, xfer, stats))
        check("C 非占用异常不算 busy",
              not _is_busy_error(ValueError("x"))
              and _is_busy_error(OSError(errno.EBUSY, "busy")))
        check("C 远端 E_BUSY 视为占用",
              _is_busy_error(protocol.FileshareError("E_BUSY", "busy")))

        # ------------------------------------------------------ 归档硬链接
        arc_src = local / "arc.txt"
        arc_src.write_bytes(b"archive me")
        fixed = time.time() - 3600
        rel = snapshot.archive_copy(state, SHARE_ID, arc_src, "arc.txt",
                                    now=fixed, link=True)
        day_root = state / "fileshare" / "archive" / SHARE_ID
        archived = day_root / rel.split("/", 1)[1]
        entries = snapshot.archive_entries(state, SHARE_ID)
        check("E 同卷删除归档为硬链接",
              os.stat(arc_src).st_ino == os.stat(archived).st_ino)
        check("E 归档时间走边车", entries and entries[0]["at"] == int(fixed),
              entries[:1])
        check("E 原文件 mtime 未被改写",
              int(os.stat(arc_src).st_mtime) != int(fixed))
        removed = snapshot.prune_archive(state, SHARE_ID, 0, now=fixed)
        check("E 清理按归档时间并删边车",
              removed == 1 and snapshot.archive_entries(state, SHARE_ID) == []
              and not Path(str(archived) + snapshot.ARCHIVE_AT_SUFFIX).exists())

        copy_rel = snapshot.archive_copy(state, SHARE_ID, arc_src, "copy.txt",
                                         now=fixed)
        copy_path = day_root / copy_rel.split("/", 1)[1]
        check("E 默认仍为复制（不与原文件同 inode）",
              os.stat(arc_src).st_ino != os.stat(copy_path).st_ino)

        # ------------------------------------------------------ 暂停传播
        engine.set_enabled(tid, False)
        reply, _ = protocol._dispatch({"op": "sync_pause"}, None, "p1", {},
                                      state_dir=state)
        check("P 暂停写入注册表并可供对端查询", reply.get("paused") is True)
        reply, _ = protocol._dispatch({"op": "sync_pause"}, None, "p2", {},
                                      state_dir=state)
        check("P 其他节点不受影响", reply.get("paused") is False)
        engine.set_enabled(tid, True)
        reply, _ = protocol._dispatch({"op": "sync_pause"}, None, "p1", {},
                                      state_dir=state)
        check("P 继续后注册表清空", reply.get("paused") is False)

        peer = PauseClient(True)
        check("P 对端暂停被识别", engine._remote_paused(peer, tid) is True)
        check("P 探针缓存不重复查询", engine._remote_paused(peer, tid) is True
              and peer.probes == 1)
        engine._wait_paused(tid)
        check("P 对端暂停进入等待态",
              (store.get(tid) or {}).get("waiting_reason") == "对端已暂停同步")

        engine.set_enabled(tid, False)
        engine.remove_task(tid)
        reply, _ = protocol._dispatch({"op": "sync_pause"}, None, "p1", {},
                                      state_dir=state)
        check("P 删除任务后清掉暂停记录", reply.get("paused") is False)

        # --------------------------------------------------- 服务端只读目标
        ro_root = state / "ro-share"
        ro_root.mkdir()
        (state / "ro-shares.json").write_text(
            json.dumps({"version": 1, "shares": [
                {"id": SHARE_ID, "name": "ro", "path": str(ro_root),
                 "access": "write"}]}),
            encoding="utf-8")
        ro_store = ShareStore(state / "ro-shares.json")
        ro_file = ro_root / "ro.txt"
        ro_file.write_bytes(b"x")
        os.chmod(ro_file, stat.S_IREAD)
        protocol._dispatch({"op": "delete", "share": SHARE_ID, "path": "ro.txt"},
                           ro_store, "p", {}, state_dir=state)
        check("R 服务端可删除只读文件", not ro_file.exists())
        ro_dst = ro_root / "ro2.txt"
        ro_dst.write_bytes(b"old")
        os.chmod(ro_dst, stat.S_IREAD)
        protocol._dispatch({"op": "write", "share": SHARE_ID, "path": "ro2.txt",
                            "offset": 0, "total": 3, "_body": b"new"},
                           ro_store, "p", {}, state_dir=state)
        check("R 服务端可覆盖只读文件",
              ro_dst.read_bytes() == b"new" and os.access(ro_dst, os.W_OK))

    print(f"\n{PASSED} PASS / {FAILED} FAIL")
    return 1 if FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())
