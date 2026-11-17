"""文件共享「快照与归档」自检。

自包含临时目录，覆盖：快照创建/列举、去重与空目录、删改增后的恢复计划、
安全恢复（不删除快照后新增的文件）、覆盖前归档、保留份数、归档清理、
路径安全与磁盘保护。输出 ``PASS``/``FAIL`` 与汇总，末尾附 ``N PASS / M FAIL``。
"""
from __future__ import annotations

import os
import shutil
import sys
import tempfile
import time
import types
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, OSError, ValueError):
    pass

import mozunitor.fileshare.snapshot as snap  # noqa: E402
from mozunitor.fileshare.snapshot import SnapshotError  # noqa: E402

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


def expect_error(name: str, fn, needle: str = "") -> None:
    try:
        fn()
    except SnapshotError as exc:
        check(name, needle in str(exc), f"消息不符：{exc}")
    except Exception as exc:                            # noqa: BLE001
        check(name, False, f"异常类型 {type(exc).__name__}: {exc}")
    else:
        check(name, False, "没有抛 SnapshotError")


def stamp(text: str) -> float:
    return time.mktime(time.strptime(text, "%Y-%m-%d %H:%M:%S"))


def main() -> int:
    t1 = stamp("2026-11-18 00:15:00")
    t2 = stamp("2026-11-18 01:15:00")
    t3 = stamp("2026-11-18 02:15:00")
    ts1, ts2, ts3 = "20261118-001500", "20261118-011500", "20261118-021500"
    check("时间点格式", snap._fmt_ts(t1) == ts1, snap._fmt_ts(t1))

    base = Path(tempfile.mkdtemp(prefix="mozu-snapshot-"))
    share_dir = base / "share"
    state = base / "state"
    try:
        contents = {"a.txt": "one", "sub/b.txt": "bee", "sub/中文 名.txt": "中文内容"}
        share_dir.mkdir(parents=True)
        for rel, text in contents.items():
            target = share_dir / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text, encoding="utf-8")
        (share_dir / "empty").mkdir()
        (share_dir / "skip.mozu-part").write_text("partial", encoding="utf-8")

        share = {"id": SHARE_ID, "path": str(share_dir), "snapshot_keep": 3}

        def read(rel: str) -> str:
            return (share_dir / rel).read_text(encoding="utf-8")

        def write(rel: str, text: str) -> None:
            target = share_dir / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text, encoding="utf-8")

        link_ready = False
        try:
            os.symlink(str(share_dir / "a.txt"), str(share_dir / "link.txt"))
            link_ready = True
        except (OSError, NotImplementedError):
            link_ready = False

        # 1) 创建快照：结构、空目录、跳过 *.mozu-part、list 字段与排序
        row1 = snap.create_snapshot(share, state, now=t1)
        expect_bytes = sum(len(text.encode("utf-8")) for text in contents.values())
        check("快照 ts 与 at", row1["ts"] == ts1 and row1["at"] == int(t1), row1)
        check("快照 files/bytes", row1["files"] == 3 and row1["bytes"] == expect_bytes, row1)
        snap1 = state / "fileshare" / "snapshots" / SHARE_ID / ts1
        check("快照保留子目录结构",
              (snap1 / "sub" / "b.txt").read_text(encoding="utf-8") == "bee")
        check("快照保留中文名",
              (snap1 / "sub" / "中文 名.txt").read_text(encoding="utf-8") == "中文内容")
        check("快照保留空目录", (snap1 / "empty").is_dir())
        check("快照跳过 *.mozu-part", not (snap1 / "skip.mozu-part").exists())
        if link_ready:
            check("快照跳过符号链接", not (snap1 / "link.txt").exists())
        rows = snap.list_snapshots(state, SHARE_ID)
        check("list_snapshots 字段",
              rows == [{"ts": ts1, "at": int(t1), "files": 3, "bytes": expect_bytes}], rows)

        # 2) 改文件 + 删文件 + 新增文件后再建快照；plan_restore 分类与 extra
        write("a.txt", "changed-long")
        (share_dir / "sub" / "b.txt").unlink()
        write("sub/new.txt", "new")
        row2 = snap.create_snapshot(share, state, now=t2)
        check("第二份快照", row2["ts"] == ts2 and row2["files"] == 3, row2)
        rows = snap.list_snapshots(state, SHARE_ID)
        check("list_snapshots 时间倒序", [r["ts"] for r in rows] == [ts2, ts1], rows)

        write("later.txt", "later")
        plan1 = snap.plan_restore(share, state, ts1)
        by_path = {row["path"]: row for row in plan1["files"]}
        check("plan 分类：restore/overwrite/skip",
              by_path["sub/b.txt"]["action"] == "restore"
              and by_path["a.txt"]["action"] == "overwrite"
              and by_path["sub/中文 名.txt"]["action"] == "skip", plan1["files"])
        check("plan extra 只提示不删除",
              [r["path"] for r in plan1["extra"]] == ["later.txt", "sub/new.txt"],
              plan1["extra"])
        check("plan counts",
              plan1["counts"] == {"restore": 1, "overwrite": 1, "skip": 1, "extra": 2},
              plan1["counts"])
        if link_ready:
            check("plan extra 跳过符号链接",
                  "link.txt" not in [r["path"] for r in plan1["extra"]])

        plan2 = snap.plan_restore(share, state, ts2)
        by_path2 = {row["path"]: row for row in plan2["files"]}
        check("plan 目标与快照一致时 skip", by_path2["sub/new.txt"]["action"] == "skip")
        check("plan 尚未恢复时被删文件不出现",
              "sub/b.txt" not in by_path2
              and [r["path"] for r in plan2["extra"]] == ["later.txt"],
              plan2["extra"])

        # 3) 安全恢复：旧内容回来、被删文件回来、新增文件保留
        result = snap.apply_restore(share, state, ts1, ["a.txt", "sub/b.txt"])
        check("安全恢复：被改文件回到旧内容", read("a.txt") == "one")
        check("安全恢复：被删文件回来", read("sub/b.txt") == "bee")
        check("安全恢复：快照后新增文件保留",
              read("sub/new.txt") == "new" and read("later.txt") == "later")
        check("apply 返回计数",
              result["restored"] == 1 and result["overwritten"] == 1
              and result["archived"] == 1 and result["errors"] == [], result)

        plan3 = snap.plan_restore(share, state, ts2)
        check("安全恢复后的文件进入 extra 提示",
              [r["path"] for r in plan3["extra"]] == ["later.txt", "sub/b.txt"],
              plan3["extra"])

        # 4) 覆盖前进入归档
        archived = snap.archive_entries(state, SHARE_ID)
        check("覆盖前归档可查到",
              len(archived) == 1 and archived[0]["path"] == "a.txt"
              and archived[0]["size"] == len("changed-long"), archived)

        zero = snap.apply_restore(share, state, ts2, ["a.txt"], archive_days=0)
        check("archive_days=0 覆盖不归档",
              zero["overwritten"] == 1 and zero["archived"] == 0
              and zero["errors"] == [], zero)
        check("archive_days=0 恢复内容正确", read("a.txt") == "changed-long")

        # 5) 路径安全
        expect_error("路径安全：恢复 ../x 被拒",
                     lambda: snap.apply_restore(share, state, ts1, ["../x"]), "路径")
        expect_error("路径安全：恢复绝对路径被拒",
                     lambda: snap.apply_restore(share, state, ts1, ["C:/x"]), "路径")
        expect_error("路径安全：恢复名单为空被拒",
                     lambda: snap.apply_restore(share, state, ts1, []), "恢复名单为空")
        expect_error("路径安全：plan 非法 share_id 被拒",
                     lambda: snap.plan_restore({"id": "../../x", "path": str(share_dir)},
                                               state, ts1), "共享 id")
        expect_error("路径安全：list 非 hex share_id 被拒",
                     lambda: snap.list_snapshots(state, "../x"), "共享 id")
        expect_error("路径安全：archive_copy 相对路径越界被拒",
                     lambda: snap.archive_copy(state, SHARE_ID, share_dir / "a.txt", "../x"),
                     "路径")
        expect_error("路径安全：归档源不存在",
                     lambda: snap.archive_copy(state, SHARE_ID, share_dir / "nope.txt",
                                               "nope.txt"), "不存在")
        expect_error("路径安全：归档源是目录",
                     lambda: snap.archive_copy(state, SHARE_ID, share_dir / "sub", "sub"),
                     "不是文件")
        expect_error("路径安全：非法快照时间点",
                     lambda: snap.plan_restore(share, state, "../x"), "快照时间点")
        expect_error("路径安全：非法删除时间点",
                     lambda: snap.remove_snapshot(state, SHARE_ID, "../x"), "快照时间点")
        expect_error("路径安全：create 非 hex 共享 id",
                     lambda: snap.create_snapshot(
                         {"id": "zzzzzz", "path": str(share_dir), "snapshot_keep": 3},
                         state, now=t1), "共享 id")
        expect_error("共享目录不存在",
                     lambda: snap.create_snapshot(
                         {"id": SHARE_ID, "path": str(base / "missing"),
                          "snapshot_keep": 3}, state), "共享目录不存在")
        check("remove_snapshot 不存在返回 False",
              snap.remove_snapshot(state, SHARE_ID, "20200101-000000") is False)

        # 6) 保留份数：keep=2 时最旧快照被删
        share_keep2 = dict(share, snapshot_keep=2)
        row3 = snap.create_snapshot(share_keep2, state, now=t3)
        check("第三份快照", row3["ts"] == ts3, row3)
        rows = snap.list_snapshots(state, SHARE_ID)
        check("keep=2 后只剩两份且最旧被删",
              [r["ts"] for r in rows] == [ts3, ts2]
              and not (state / "fileshare" / "snapshots" / SHARE_ID / ts1).exists(), rows)

        check("remove_snapshot 成功", snap.remove_snapshot(state, SHARE_ID, ts2) is True)
        check("remove 后剩一份", len(snap.list_snapshots(state, SHARE_ID)) == 1)
        check("同一份再删返回 False",
              snap.remove_snapshot(state, SHARE_ID, ts2) is False)

        # 7) prune_snapshots 直接调用
        check("prune_snapshots keep=0 全清", snap.prune_snapshots(state, SHARE_ID, 0) == 1)
        check("prune 后无快照", snap.list_snapshots(state, SHARE_ID) == [])

        # 8) 归档：重名后缀、倒序、按天清理
        path1 = snap.archive_copy(state, SHARE_ID, share_dir / "later.txt",
                                  "later.txt", now=t1)
        path2 = snap.archive_copy(state, SHARE_ID, share_dir / "later.txt",
                                  "later.txt", now=t2)
        day = time.strftime("%Y-%m-%d", time.localtime(t1))
        check("archive_copy 返回归档相对路径",
              path1 == f"{SHARE_ID}/{day}/later.txt"
              and path2 == f"{SHARE_ID}/{day}/later.011500.txt", (path1, path2))
        check("归档副本可定位", (state / "fileshare" / "archive" / path2).is_file())
        entries = snap.archive_entries(state, SHARE_ID)
        paths = [row["path"] for row in entries]
        check("归档重名追加 .HHMMSS",
              "later.txt" in paths and "later.011500.txt" in paths, paths)
        check("归档时间倒序",
              paths.index("later.011500.txt") < paths.index("later.txt"), paths)
        check("prune_archive days=1 保留当天",
              snap.prune_archive(state, SHARE_ID, 1, now=t2) == 0
              and len(snap.archive_entries(state, SHARE_ID)) >= 2)
        removed = snap.prune_archive(state, SHARE_ID, 0, now=t2)
        check("prune_archive days=0 清空",
              removed >= 2 and snap.archive_entries(state, SHARE_ID) == [], removed)
        expect_error("prune_archive 天数非法",
                     lambda: snap.prune_archive(state, SHARE_ID, "x"), "保留天数")

        # 9) 未变文件用硬链接去重（文件系统不支持时跳过）
        def hardlink_ok(folder: Path) -> bool:
            src, dst = folder / "hl-src", folder / "hl-dst"
            try:
                src.write_text("x", encoding="utf-8")
                os.link(src, dst)
                return True
            except OSError:
                return False
            finally:
                for item in (src, dst):
                    try:
                        item.unlink()
                    except OSError:
                        pass

        if hardlink_ok(base):
            snap.create_snapshot(share, state, now=t1)
            snap.create_snapshot(share, state, now=t2)
            first = state / "fileshare" / "snapshots" / SHARE_ID / ts1 / "a.txt"
            second = state / "fileshare" / "snapshots" / SHARE_ID / ts2 / "a.txt"
            check("未变化文件用硬链接去重", os.path.samefile(first, second),
                  f"{first} vs {second}")
        else:
            print("SKIP  硬链接去重（当前文件系统不支持硬链接）")

        # 10) 磁盘保护：monkeypatch shutil.disk_usage
        snap.prune_snapshots(state, SHARE_ID, 0)
        original_usage = snap.shutil.disk_usage
        try:
            snap.shutil.disk_usage = lambda _path: types.SimpleNamespace(
                total=10 * 1024 ** 3, free=1 * 1024 ** 3)
            expect_error("磁盘保护：剩余 < 2 GB 拒绝",
                         lambda: snap.create_snapshot(share, state, now=t3),
                         "磁盘空间不足")
            snap.shutil.disk_usage = lambda _path: types.SimpleNamespace(
                total=100 * 1024 ** 3, free=3 * 1024 ** 3)
            expect_error("磁盘保护：剩余 < 5% 拒绝",
                         lambda: snap.create_snapshot(share, state, now=t3),
                         "磁盘空间不足")
        finally:
            snap.shutil.disk_usage = original_usage
        check("磁盘保护跳过后没有新快照", snap.list_snapshots(state, SHARE_ID) == [])
    finally:
        shutil.rmtree(base, ignore_errors=True)

    print()
    print(f"{PASSED} PASS / {FAILED} FAIL")
    return 0 if FAILED == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
