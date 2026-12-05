"""冲突副本的识别与处置：路径校验、归档、保留一侧。"""
from __future__ import annotations

import os
import re

from . import snapshot
from .protocol import FileshareError

CONFLICT_NAME_RE = re.compile(
    r"^(?P<base>.+?)\.conflict-(?P<label>.+)-(?P<date>\d{8})-(?P<time>\d{6})"
    r"(?P<ext>\.[^.]*)?$")


def _writable(path: str) -> None:
    os.chmod(path, os.stat(path).st_mode | 0o200)


def targets(root_path: str, rel: str) -> tuple[str, str, str]:
    """返回 (副本绝对路径, 当前文件绝对路径, 当前文件名)，并挡住越界与伪副本。"""
    parts = [p for p in str(rel or "").split("/") if p]
    base = os.path.normpath(root_path)
    if not parts or any(p in (".", "..") for p in parts):
        raise FileshareError("E_PATH", "路径不合法")
    full = os.path.normpath(os.path.join(base, *parts))
    if not full.startswith(base + os.sep) or not os.path.isfile(full):
        raise FileshareError("E_NOTFOUND", "冲突副本不存在")
    match = CONFLICT_NAME_RE.match(os.path.basename(full))
    if not match:
        raise FileshareError("E_PATH", "不是冲突副本")
    orig_name = match.group("base") + (match.group("ext") or "")
    return full, os.path.join(os.path.dirname(full), orig_name), orig_name


def apply(root_path: str, rel: str, op: str, *,
          archive_id: str, state_dir: str) -> dict:
    """op=keep_current 删除副本，op=use_copy 归档当前后用副本覆盖。"""
    full, orig_full, orig_name = targets(root_path, rel)
    head, _, _ = str(rel).rpartition("/")
    orig_rel = f"{head}/{orig_name}" if head else orig_name
    if op == "keep_current":
        if not os.path.isfile(orig_full):
            raise FileshareError("E_STATE", "当前文件已不存在，无法保留")
        snapshot.archive_copy(state_dir, archive_id, full, str(rel), link=True)
        _writable(full)
        os.remove(full)
        return {"op": op, "kept": orig_rel, "removed": str(rel)}
    if op == "use_copy":
        if os.path.isfile(orig_full):
            snapshot.archive_copy(state_dir, archive_id, orig_full, orig_rel, link=True)
            _writable(orig_full)
        _writable(full)
        os.replace(full, orig_full)
        return {"op": op, "kept": orig_rel, "source": str(rel)}
    raise FileshareError("E_OP", "未知冲突处理动作")
