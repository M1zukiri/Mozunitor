"""冲突副本处置自检：归档后覆盖 / 保留当前 / 路径与状态校验。"""
from __future__ import annotations

import os
import shutil
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from mozunitor.fileshare import conflicts, snapshot  # noqa: E402
from mozunitor.fileshare.protocol import FileshareError  # noqa: E402


def main() -> int:
    ok = True

    def check(name: str, cond: bool) -> None:
        nonlocal ok
        ok = ok and bool(cond)
        print(f"{'PASS' if cond else 'FAIL'} {name}")

    def write(path: str, text: str) -> None:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as fh:
            fh.write(text)

    def read(path: str) -> str:
        with open(path, encoding="utf-8") as fh:
            return fh.read()

    def archived(state: str, rel: str) -> str:
        rows = snapshot.archive_entries(state, "a1b2c3")
        for row in rows:
            if row["path"] == rel:
                return os.path.join(state, "fileshare", "archive", "a1b2c3",
                                    row["date"], rel)
        return ""

    root = tempfile.mkdtemp(prefix="mozu-conf-")
    try:
        state = os.path.join(root, "state")
        share = os.path.join(root, "share")
        os.makedirs(state)
        os.makedirs(share)

        # 1. 用副本覆盖当前：当前先归档，副本内容落到原名
        write(os.path.join(share, "a.txt"), "old")
        write(os.path.join(share, "a.txt.conflict-m1k-20261205-140000"), "new")
        res = conflicts.apply(share, "a.txt.conflict-m1k-20261205-140000",
                              "use_copy", archive_id="a1b2c3", state_dir=state)
        check("use_copy 返回原名", res["kept"] == "a.txt")
        check("use_copy 覆盖内容", read(os.path.join(share, "a.txt")) == "new")
        check("use_copy 删除副本",
              not os.path.exists(os.path.join(share, "a.txt.conflict-m1k-20261205-140000")))
        old = archived(state, "a.txt")
        check("use_copy 归档当前", bool(old) and read(old) == "old")

        # 2. 当前不存在时，用副本直接补位
        write(os.path.join(share, "b.txt.conflict-m1k-20261205-140001"), "only")
        conflicts.apply(share, "b.txt.conflict-m1k-20261205-140001",
                        "use_copy", archive_id="a1b2c3", state_dir=state)
        check("use_copy 当前缺失时补位", read(os.path.join(share, "b.txt")) == "only")

        # 3. 保留当前：删副本但当前不动
        write(os.path.join(share, "c.txt"), "keep")
        write(os.path.join(share, "c.txt.conflict-m1k-20261205-140002"), "drop")
        res = conflicts.apply(share, "c.txt.conflict-m1k-20261205-140002",
                              "keep_current", archive_id="a1b2c3", state_dir=state)
        check("keep_current 当前保留", read(os.path.join(share, "c.txt")) == "keep")
        check("keep_current 删除副本",
              not os.path.exists(os.path.join(share, "c.txt.conflict-m1k-20261205-140002")))
        dropped = archived(state, "c.txt.conflict-m1k-20261205-140002")
        check("keep_current 先归档副本", bool(dropped) and read(dropped) == "drop")

        # 4. 只读目标可覆盖
        write(os.path.join(share, "ro.txt"), "ro-old")
        os.chmod(os.path.join(share, "ro.txt"), 0o444)
        write(os.path.join(share, "ro.txt.conflict-m1k-20261205-140003"), "ro-new")
        conflicts.apply(share, "ro.txt.conflict-m1k-20261205-140003",
                        "use_copy", archive_id="a1b2c3", state_dir=state)
        check("use_copy 越过只读位", read(os.path.join(share, "ro.txt")) == "ro-new")

        # 5. 当前缺失时不能「保留当前」
        write(os.path.join(share, "d.conflict-m1k-20261205-140004"), "x")
        try:
            conflicts.apply(share, "d.conflict-m1k-20261205-140004",
                            "keep_current", archive_id="a1b2c3", state_dir=state)
            check("keep_current 缺当前文件应报错", False)
        except FileshareError as exc:
            check("keep_current 缺当前文件应报错", exc.code == "E_STATE")

        # 6. 越界与伪副本
        for rel in ("../x.conflict-a-20261205-140000", "plain.txt"):
            try:
                conflicts.targets(share, rel)
                check(f"拒绝 {rel}", False)
            except FileshareError as exc:
                check(f"拒绝 {rel}", exc.code in ("E_PATH", "E_NOTFOUND"))
    finally:
        shutil.rmtree(root, ignore_errors=True)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
