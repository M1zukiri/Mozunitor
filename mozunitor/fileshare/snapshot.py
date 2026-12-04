"""共享目录的「共享级快照与归档」。

三块能力，全部以 ``state_dir``（即 ``.state`` 根）下 ``fileshare`` 子目录为仓库：

- **快照**：``.state/fileshare/snapshots/<share_id>/<YYYYMMDD-HHMMSS>/``，
  按共享根的相对目录结构保存普通文件；与上一份快照同路径且 ``size``/``mtime_ns``
  都相同的文件用硬链接去重（跨卷等失败时退回复制）。
- **归档**：``.state/fileshare/archive/<share_id>/<YYYY-MM-DD>/<相对路径>``，
  用于协议层在文件被对端删除/覆盖前留底，也用于安全恢复重写前备份原文件。
- **安全恢复**：只补回缺失/内容不同的文件，快照之后新增的文件只提示不删除；
  恢复名单由 :func:`plan_restore` 给出、UI 确认后再交给 :func:`apply_restore`。

所有对外路径都是共享内相对路径、``/`` 分隔；``share_id`` 只接受 6 位 hex，
快照时间点只接受 ``YYYYMMDD-HHMMSS``，避免配置或请求里的字符串拼成越界路径。
"""
from __future__ import annotations

import os
import re
import shutil
import time
from pathlib import Path
from typing import Iterator

ID_RE = re.compile(r"^[0-9a-f]{6}$")
TS_RE = re.compile(r"^[0-9]{8}-[0-9]{6}$")
DAY_RE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
_DRIVE_RE = re.compile(r"^[A-Za-z]:")
REPARSE_FLAG = 0x400
PART_SUFFIX = ".mozu-part"
ARCHIVE_AT_SUFFIX = ".mozu-at"
MIN_FREE_BYTES = 2 * 1024 ** 3
MIN_FREE_RATIO = 0.05


class SnapshotError(ValueError):
    """快照/恢复/归档失败；``str(exc)`` 直接给 UI 展示。"""


# ---------------------------------------------------------------- 路径与校验
def _check_share_id(share_id: object) -> str:
    sid = share_id if isinstance(share_id, str) else ""
    if not ID_RE.match(sid):
        raise SnapshotError("共享 id 不合法")
    return sid


def _ts_epoch(ts: str) -> int:
    try:
        return int(time.mktime(time.strptime(ts, "%Y%m%d-%H%M%S")))
    except (ValueError, OverflowError, OSError) as exc:
        raise SnapshotError("快照时间点不合法") from exc


def _check_ts(ts: object) -> str:
    if not isinstance(ts, str) or not TS_RE.match(ts):
        raise SnapshotError("快照时间点不合法")
    _ts_epoch(ts)
    return ts


def _fmt_ts(when: float) -> str:
    return time.strftime("%Y%m%d-%H%M%S", time.localtime(when))


def _clean_rel(rel: object) -> str:
    """共享内相对路径：拒绝绝对路径、盘符、``..`` 与反斜杠。"""
    if not isinstance(rel, str) or not rel:
        raise SnapshotError("路径不合法")
    if "\x00" in rel or "\\" in rel:
        raise SnapshotError("路径不合法")
    if rel.startswith("/") or _DRIVE_RE.match(rel):
        raise SnapshotError("路径必须是共享内相对路径")
    if any(ord(ch) < 32 for ch in rel):
        raise SnapshotError("路径不能含控制字符")
    parts = rel.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise SnapshotError("路径不能包含 . 或 ..")
    return "/".join(parts)


def _norm(path: str) -> str:
    return os.path.normcase(os.path.realpath(os.path.abspath(path)))


def _inside(parent: Path, child: Path) -> bool:
    base = _norm(str(parent)).rstrip("\\/")
    target = _norm(str(child))
    return target == base or target.startswith(base + os.sep)


def _safe_join(base: Path, rel: str) -> Path:
    """把相对路径拼到基准目录下；展开后的真实路径必须仍在基准目录内。"""
    rel = _clean_rel(rel)
    joined = Path(base) / Path(*rel.split("/"))
    if not _inside(Path(base), joined):
        raise SnapshotError("路径越界")
    return joined


def _is_link(path: str) -> bool:
    if os.path.islink(path):
        return True
    try:
        st = os.lstat(path)
    except OSError:
        return True
    attrs = int(getattr(st, "st_file_attributes", 0) or 0)
    return bool(attrs & REPARSE_FLAG)


def _share_root(share: dict) -> Path:
    if not isinstance(share, dict):
        raise SnapshotError("共享声明不合法")
    raw = share.get("path")
    if not isinstance(raw, str) or not raw.strip():
        raise SnapshotError("共享缺少目录路径")
    root = Path(raw)
    if not root.is_absolute():
        raise SnapshotError("共享目录必须是绝对路径")
    try:
        real = root.resolve(strict=True)
    except OSError as exc:
        raise SnapshotError(f"共享目录不存在：{exc}") from exc
    if not real.is_dir():
        raise SnapshotError("共享目录不存在或不是文件夹")
    return real


def _share_keep(share: dict) -> int:
    try:
        keep = int(share.get("snapshot_keep"))
    except (TypeError, ValueError, AttributeError) as exc:
        raise SnapshotError("快照保留份数不合法") from exc
    if not 1 <= keep <= 100:
        raise SnapshotError("快照保留份数不合法")
    return keep


def _snapshots_root(state_dir: Path) -> Path:
    return Path(state_dir) / "fileshare" / "snapshots"


def _archive_root(state_dir: Path) -> Path:
    return Path(state_dir) / "fileshare" / "archive"


# ---------------------------------------------------------------- 目录扫描
def _snapshot_dirs(snap_root: Path) -> list[tuple[str, int, Path]]:
    """快照目录列表：``[(ts, at, path)]``，按时间倒序。非法目录名直接忽略。"""
    try:
        entries = list(snap_root.iterdir())
    except OSError:
        return []
    rows: list[tuple[str, int, Path]] = []
    for entry in entries:
        if not entry.is_dir() or _is_link(str(entry)):
            continue
        try:
            at = _ts_epoch(entry.name)
        except SnapshotError:
            continue
        rows.append((entry.name, at, entry))
    rows.sort(key=lambda row: (row[1], row[0]), reverse=True)
    return rows


def _latest_snapshot_dir(snap_root: Path) -> Path | None:
    rows = _snapshot_dirs(snap_root)
    return rows[0][2] if rows else None


def _walk_files(root: Path, *, skip_parts: bool) -> Iterator[tuple[str, str, os.stat_result]]:
    """递归列出普通文件；跳过符号链接/重解析点与 ``*.mozu-part``（可选）。"""
    for current, dirs, names in os.walk(str(root)):
        dirs[:] = sorted(d for d in dirs
                         if not _is_link(os.path.join(current, d)))
        for name in sorted(names):
            if skip_parts and name.endswith(PART_SUFFIX):
                continue
            full = os.path.join(current, name)
            if _is_link(full):
                continue
            try:
                st = os.stat(full)
            except OSError:
                continue
            rel = os.path.relpath(full, str(root)).replace(os.sep, "/")
            yield rel, full, st


def _snapshot_counts(path: Path) -> tuple[int, int]:
    files = total = 0
    for _rel, _full, st in _walk_files(path, skip_parts=False):
        files += 1
        total += int(st.st_size)
    return files, total


def _disk_guard(path: Path) -> None:
    """写入目标所在卷的磁盘保护：剩余 < 2 GB 或 < 5% 时不落快照。"""
    probe = Path(path)
    while not probe.exists() and probe != probe.parent:
        probe = probe.parent
    try:
        usage = shutil.disk_usage(str(probe))
    except OSError as exc:
        raise SnapshotError(f"检查磁盘空间失败：{exc}") from exc
    total = int(getattr(usage, "total", 0) or 0)
    free = int(getattr(usage, "free", 0) or 0)
    low_ratio = total > 0 and free / total < MIN_FREE_RATIO
    if free < MIN_FREE_BYTES or low_ratio:
        raise SnapshotError("磁盘空间不足，已跳过快照")


# ---------------------------------------------------------------- 快照
def list_snapshots(state_dir: Path, share_id: str) -> list[dict]:
    """列出共享的快照，按时间倒序；每项 ``{ts, at, files, bytes}``。"""
    sid = _check_share_id(share_id)
    snap_root = _snapshots_root(state_dir) / sid
    rows: list[dict] = []
    for ts, at, path in _snapshot_dirs(snap_root):
        files, total = _snapshot_counts(path)
        rows.append({"ts": ts, "at": at, "files": files, "bytes": total})
    return rows


def create_snapshot(share: dict, state_dir: Path, *, now: float | None = None) -> dict:
    """为共享目录建一份快照，返回该快照在 :func:`list_snapshots` 里的那一行。

    ``share`` 需含 ``id`` / ``path`` / ``snapshot_keep``；目录不存在或读失败抛
    :class:`SnapshotError`。磁盘空间不足时不建快照。同类同秒重复调用时把时间点
    顺延到下一个空闲秒，保证目录名仍是 ``YYYYMMDD-HHMMSS``。扫描期间消失的文件跳过；
    复制失败则清理这一份半成品并报错，不留下缺文件的快照。
    """
    sid = _check_share_id(share.get("id") if isinstance(share, dict) else None)
    keep = _share_keep(share)
    root = _share_root(share)

    snap_root = _snapshots_root(state_dir) / sid
    _disk_guard(snap_root)
    stamp = float(time.time() if now is None else now)
    target = snap_root / _fmt_ts(stamp)
    while target.exists():
        stamp += 1.0
        target = snap_root / _fmt_ts(stamp)

    previous = _latest_snapshot_dir(snap_root)
    try:
        target.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        raise SnapshotError(f"创建快照目录失败：{exc}") from exc

    files = total = 0
    try:
        for current, dirs, names in os.walk(str(root)):
            dirs[:] = sorted(d for d in dirs
                             if not _is_link(os.path.join(current, d)))
            rel_dir = os.path.relpath(current, str(root)).replace(os.sep, "/")
            dest_dir = target if rel_dir == "." else target / Path(*rel_dir.split("/"))
            try:
                dest_dir.mkdir(parents=True, exist_ok=True)
            except OSError as exc:
                raise SnapshotError(f"创建快照目录失败：{exc}") from exc
            for name in sorted(names):
                if name.endswith(PART_SUFFIX):
                    continue
                source = os.path.join(current, name)
                if _is_link(source):
                    continue
                try:
                    st = os.stat(source)
                except OSError:
                    continue                       # 扫描期间消失的文件跳过
                rel = name if rel_dir == "." else f"{rel_dir}/{name}"
                dest = dest_dir / name
                linked = False
                if previous is not None:
                    prev_file = previous / Path(*rel.split("/"))
                    try:
                        prev_st = os.stat(prev_file)
                    except OSError:
                        prev_st = None
                    if (prev_st is not None
                            and int(prev_st.st_size) == int(st.st_size)
                            and int(prev_st.st_mtime_ns) == int(st.st_mtime_ns)):
                        try:
                            os.link(prev_file, dest)
                            linked = True
                        except OSError:
                            linked = False       # 跨卷/不支持硬链接：退回复制
                if not linked:
                    try:
                        shutil.copy2(source, dest)
                    except OSError as exc:
                        raise SnapshotError(f"创建快照失败：{rel}：{exc}") from exc
                files += 1
                total += int(st.st_size)
    except SnapshotError:
        shutil.rmtree(str(target), ignore_errors=True)
        raise
    except OSError as exc:
        shutil.rmtree(str(target), ignore_errors=True)
        raise SnapshotError(f"创建快照失败：{exc}") from exc

    prune_snapshots(state_dir, sid, keep)
    return {"ts": target.name, "at": int(stamp), "files": files, "bytes": total}


def remove_snapshot(state_dir: Path, share_id: str, ts: str) -> bool:
    """删除一份快照；不存在返回 False。"""
    sid = _check_share_id(share_id)
    stamp = _check_ts(ts)
    path = _snapshots_root(state_dir) / sid / stamp
    if not path.is_dir() or _is_link(str(path)):
        return False
    try:
        shutil.rmtree(str(path))
    except OSError as exc:
        raise SnapshotError(f"删除快照失败：{exc}") from exc
    return True


def _require_snapshot(state_dir: Path, share_id: str, ts: str) -> Path:
    path = _snapshots_root(state_dir) / share_id / ts
    if not path.is_dir() or _is_link(str(path)):
        raise SnapshotError("快照不存在")
    return path


def prune_snapshots(state_dir: Path, share_id: str, keep: int) -> int:
    """只保留最新 ``keep`` 份快照，返回删除数量（``keep=0`` 表示全删）。"""
    sid = _check_share_id(share_id)
    try:
        limit = max(0, int(keep))
    except (TypeError, ValueError) as exc:
        raise SnapshotError("快照保留份数不合法") from exc
    rows = _snapshot_dirs(_snapshots_root(state_dir) / sid)
    removed = 0
    for _ts, _at, path in rows[limit:]:
        shutil.rmtree(str(path), ignore_errors=True)
        if not path.exists():
            removed += 1
    return removed


# ---------------------------------------------------------------- 安全恢复
def plan_restore(share: dict, state_dir: Path, ts: str) -> dict:
    """生成安全恢复名单，不写任何文件。

    返回 ``{"snapshot","files","extra","counts"}``；``files`` 逐项给 ``action``：

    - ``restore``：目标缺失；
    - ``overwrite``：目标存在，但 ``size`` 或 ``mtime_ns`` 与快照不同；
    - ``skip``：内容相同，或目标不可安全写（链接/目录/读不到）。

    ``extra`` 是快照之后新增的文件，只提示不删除（安全恢复不清理）。
    """
    sid = _check_share_id(share.get("id") if isinstance(share, dict) else None)
    root = _share_root(share)
    stamp = _check_ts(ts)
    snap = _require_snapshot(state_dir, sid, stamp)

    snapshot_files: dict[str, dict] = {}
    for rel, _full, st in _walk_files(snap, skip_parts=True):
        rel = _clean_rel(rel)
        snapshot_files[rel] = {"size": int(st.st_size),
                               "mtime_ns": int(st.st_mtime_ns)}

    files: list[dict] = []
    for rel in sorted(snapshot_files, key=lambda text: text.lower()):
        meta = snapshot_files[rel]
        target = _safe_join(root, rel)
        if os.path.islink(str(target)):
            action, reason = "skip", "目标是符号链接/重解析点"
        elif not target.exists():
            action, reason = "restore", "目标缺失"
        elif _is_link(str(target)):
            action, reason = "skip", "目标是符号链接/重解析点"
        elif not target.is_file():
            action, reason = "skip", "目标同名路径不是文件"
        else:
            try:
                tst = target.stat()
            except OSError as exc:
                action, reason = "skip", f"无法读取目标：{exc}"
            else:
                same_size = int(tst.st_size) == meta["size"]
                same_mtime = int(tst.st_mtime_ns) == meta["mtime_ns"]
                if same_size and same_mtime:
                    action, reason = "skip", "内容相同（大小与修改时间一致）"
                else:
                    action = "overwrite"
                    if not same_size and not same_mtime:
                        reason = "大小与修改时间不同"
                    elif not same_size:
                        reason = "大小不同"
                    else:
                        reason = "修改时间不同"
        files.append({"path": rel, "action": action,
                      "size": meta["size"], "reason": reason})

    extra = [{"path": rel, "size": int(st.st_size)}
             for rel, _full, st in _walk_files(root, skip_parts=True)
             if rel not in snapshot_files]
    extra.sort(key=lambda row: row["path"].lower())

    counts = {"restore": 0, "overwrite": 0, "skip": 0, "extra": len(extra)}
    for row in files:
        counts[row["action"]] += 1
    return {"snapshot": stamp, "files": files, "extra": extra, "counts": counts}


def apply_restore(share: dict, state_dir: Path, ts: str, paths: list[str],
                  *, archive_days: int = 30) -> dict:
    """按名单执行安全恢复：只写 ``paths`` 里的文件，不动其他文件。

    覆盖已有文件前先 :func:`archive_copy` 原文件；``paths`` 应来自
    :func:`plan_restore` 的 ``restore``/``overwrite`` 项，为空抛 :class:`SnapshotError`。
    ``archive_days<=0`` 与协议层归档回调一致，视为不保留归档：覆盖前不归档，
    也不在恢复时清理旧归档（按天清理由巡检调用 :func:`prune_archive` 完成）。
    返回 ``{"restored","overwritten","archived","errors":[{"path","error"}]}``。
    """
    sid = _check_share_id(share.get("id") if isinstance(share, dict) else None)
    root = _share_root(share)
    stamp = _check_ts(ts)
    snap = _require_snapshot(state_dir, sid, stamp)
    if not isinstance(paths, (list, tuple)):
        raise SnapshotError("恢复名单不合法")
    cleaned: list[str] = []
    seen: set[str] = set()
    for rel in paths:
        text = _clean_rel(rel)
        if text not in seen:
            seen.add(text)
            cleaned.append(text)
    if not cleaned:
        raise SnapshotError("恢复名单为空")
    try:
        keep_days = int(archive_days)
    except (TypeError, ValueError):
        keep_days = 30

    result: dict = {"restored": 0, "overwritten": 0, "archived": 0, "errors": []}
    for rel in cleaned:
        source = snap / Path(*rel.split("/"))
        if _is_link(str(source)) or not source.is_file():
            result["errors"].append({"path": rel, "error": "快照中没有这个文件"})
            continue
        try:
            target = _safe_join(root, rel)
            if os.path.islink(str(target)) or (target.exists()
                                               and _is_link(str(target))):
                raise SnapshotError("目标同名路径不是文件")
            if target.exists():
                if not target.is_file():
                    raise SnapshotError("目标同名路径不是文件")
                if keep_days > 0:
                    archive_copy(state_dir, sid, target, rel)
                    result["archived"] += 1
                shutil.copy2(str(source), str(target))
                result["overwritten"] += 1
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(str(source), str(target))
                result["restored"] += 1
        except SnapshotError as exc:
            result["errors"].append({"path": rel, "error": str(exc)})
        except OSError as exc:
            result["errors"].append({"path": rel,
                                     "error": f"{type(exc).__name__}: {exc}"})

    if keep_days > 0:
        try:
            prune_archive(state_dir, sid, keep_days)
        except (SnapshotError, OSError):
            pass                                 # 清理失败不影响恢复结果
    return result


# ---------------------------------------------------------------- 归档
def archive_copy(state_dir: Path, share_id: str, source: Path, rel: str,
                 *, now: float | None = None, link: bool = False) -> str:
    """把共享内一个文件复制进归档，返回归档根相对路径 ``<share_id>/<日期>/<路径>``。

    ``rel`` 决定归档里的存放位置与文件名；重名时在扩展名前追加 ``.<HHMMSS>``，
    同秒再冲突顺延 ``-2``、``-3``…。归档副本的 ``mtime`` 改写为归档动作时间，
    方便按时间倒序列出与按天清理。``link=True`` 且同卷时用硬链接避免整文件复制，
    归档时间写进同名 ``*.mozu-at`` 边车；``source`` 由调用方保证来自共享根。
    """
    sid = _check_share_id(share_id)
    rel = _clean_rel(rel)
    src = Path(source)
    try:
        if not src.exists():
            raise SnapshotError("归档源文件不存在")
        if not src.is_file():
            raise SnapshotError("归档源不是文件")
    except OSError as exc:
        raise SnapshotError(f"读取归档源失败：{exc}") from exc

    when = float(time.time() if now is None else now)
    day = time.strftime("%Y-%m-%d", time.localtime(when))
    day_root = _archive_root(state_dir) / sid / day
    target = _safe_join(day_root, rel)
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        raise SnapshotError(f"创建归档目录失败：{exc}") from exc
    if target.exists() or os.path.islink(str(target)):
        stamp = time.strftime("%H%M%S", time.localtime(when))
        candidate = target.with_name(f"{target.stem}.{stamp}{target.suffix}")
        counter = 2
        while candidate.exists() or os.path.islink(str(candidate)):
            candidate = target.with_name(
                f"{target.stem}.{stamp}-{counter}{target.suffix}")
            counter += 1
        target = candidate
    linked = False
    if link:
        try:
            same_volume = os.stat(str(src)).st_dev == os.stat(str(day_root)).st_dev
        except OSError:
            same_volume = False
        if same_volume:
            try:
                os.link(str(src), str(target))
                linked = True
            except OSError:
                linked = False
    if linked:
        try:
            side = Path(str(target) + ARCHIVE_AT_SUFFIX)
            side.write_text(repr(when), "utf-8")
            os.utime(str(side), (when, when))
        except OSError:
            pass
    else:
        try:
            shutil.copy2(str(src), str(target))
            os.utime(str(target), (when, when))
        except OSError as exc:
            raise SnapshotError(f"归档失败：{exc}") from exc
    try:
        stored = target.relative_to(day_root).as_posix()
    except ValueError as exc:                    # 理论上不可达：_safe_join 已校验
        raise SnapshotError("归档路径越界") from exc
    return f"{sid}/{day}/{stored}"


def _archive_at(full: Path, st) -> int:
    side = Path(str(full) + ARCHIVE_AT_SUFFIX)
    try:
        if side.is_file():
            return int(float(side.read_text("utf-8")))
    except (OSError, ValueError):
        pass
    return int(st.st_mtime)


def archive_entries(state_dir: Path, share_id: str) -> list[dict]:
    """列出归档文件，按归档时间倒序；每项 ``{date, path, size, at}``。"""
    sid = _check_share_id(share_id)
    root = _archive_root(state_dir) / sid
    if not root.is_dir() or _is_link(str(root)):
        return []
    try:
        day_dirs = sorted(entry for entry in root.iterdir() if entry.is_dir())
    except OSError:
        return []
    rows: list[dict] = []
    for day_dir in day_dirs:
        if _is_link(str(day_dir)) or not DAY_RE.match(day_dir.name):
            continue
        for rel, full, st in _walk_files(day_dir, skip_parts=False):
            if rel.endswith(ARCHIVE_AT_SUFFIX):
                continue
            rows.append({"date": day_dir.name, "path": rel,
                         "size": int(st.st_size), "at": _archive_at(full, st)})
    rows.sort(key=lambda row: (-int(row["at"]), row["path"].lower()))
    return rows


def _prune_empty_dirs(root: Path) -> None:
    for current, _dirs, _names in os.walk(str(root), topdown=False):
        try:
            os.rmdir(current)
        except OSError:
            pass


def prune_archive(state_dir: Path, share_id: str, days: int, *,
                  now: float | None = None) -> int:
    """删除早于 ``days`` 天的归档文件；``days<=0`` 表示全部清空。返回删除数量。"""
    sid = _check_share_id(share_id)
    try:
        keep_days = int(days)
    except (TypeError, ValueError) as exc:
        raise SnapshotError("归档保留天数必须是整数") from exc
    when = float(time.time() if now is None else now)
    cutoff = when - keep_days * 86400
    root = _archive_root(state_dir) / sid
    if not root.is_dir() or _is_link(str(root)):
        return 0
    removed = 0
    for rel, full, st in _walk_files(root, skip_parts=False):
        if rel.endswith(ARCHIVE_AT_SUFFIX):
            continue
        at = _archive_at(full, st)
        if keep_days > 0 and at >= cutoff:
            continue
        try:
            os.remove(full)
            side = Path(str(full) + ARCHIVE_AT_SUFFIX)
            if side.is_file():
                side.unlink()
        except OSError:
            continue
        removed += 1
    _prune_empty_dirs(root)
    return removed
