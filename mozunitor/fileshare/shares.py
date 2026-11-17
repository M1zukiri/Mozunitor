"""文件共享声明：本机开放目录的增删改与路径校验。

状态落在 ``.state/fileshare/shares.json``；所有对外路径都以共享根为基准，
由 :meth:`ShareStore.resolve` 统一做越界、重解析点与禁用目录校验。
"""
from __future__ import annotations

import json
import os
import re
import secrets
import threading
import time
from pathlib import Path

ACCESS = ("read", "write")
NAME_MAX = 32
REPARSE_FLAG = 0x400
_ID_RE = re.compile(r"^[0-9a-f]{6}$")


class ShareError(ValueError):
    """共享声明或路径不合法；message 直接给 UI。"""


def _is_reparse(path: str) -> bool:
    try:
        st = os.lstat(path)
    except OSError:
        return False
    attrs = int(getattr(st, "st_file_attributes", 0) or 0)
    return bool(attrs & REPARSE_FLAG) or os.path.islink(path)


def _norm(path: str) -> str:
    return os.path.normcase(os.path.realpath(os.path.abspath(path)))


def _inside(parent: str, child: str) -> bool:
    parent = _norm(parent).rstrip("\\/")
    child = _norm(child)
    return child == parent or child.startswith(parent + os.sep)


class ShareStore:
    """共享声明持久化；线程安全，供 WebDAV 代理与面板共用。"""

    def __init__(self, path: Path, forbidden: tuple[str, ...] = ()):
        self.path = Path(path)
        self._lock = threading.RLock()
        self._shares: list[dict] = []
        self._forbidden = [p for p in (_norm(f) for f in forbidden if f)]
        self._load()

    # ---------------------------------------------------------------- 持久化
    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return
        rows = raw.get("shares") if isinstance(raw, dict) else None
        if not isinstance(rows, list):
            return
        clean = []
        for row in rows:
            if not isinstance(row, dict):
                continue
            try:
                clean.append(self._clean(row, check_path=False))
            except ShareError:
                continue
        self._shares = clean

    def _save(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_name(self.path.name + ".tmp")
        tmp.write_text(json.dumps({"version": 1, "shares": self._shares},
                                  ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, self.path)

    def _clean(self, row: dict, *, check_path: bool) -> dict:
        sid = str(row.get("id") or "")
        if not _ID_RE.match(sid):
            raise ShareError("共享 id 不合法")
        name = str(row.get("name") or "").strip()
        if not (1 <= len(name) <= NAME_MAX):
            raise ShareError(f"名称需 1-{NAME_MAX} 个字符")
        if any(ord(ch) < 32 for ch in name):
            raise ShareError("名称不能含控制字符")
        path = str(row.get("path") or "").strip()
        if not path:
            raise ShareError("缺少目录路径")
        if not os.path.isabs(path):
            raise ShareError("目录必须是绝对路径")
        if check_path:
            self._check_root(path)
        access = str(row.get("access") or "read")
        if access not in ACCESS:
            raise ShareError("权限只能是 read 或 write")
        try:
            archive_days = int(row.get("archive_days", 30))
            snapshot_hours = int(row.get("snapshot_hours", 24))
            snapshot_keep = int(row.get("snapshot_keep", 7))
        except (TypeError, ValueError):
            raise ShareError("归档天数与快照设置必须是整数")
        if not (0 <= archive_days <= 3650):
            raise ShareError("归档保留天数需在 0-3650 之间")
        if not (0 <= snapshot_hours <= 720):
            raise ShareError("快照频率需在 0-720 小时之间")
        if not (1 <= snapshot_keep <= 100):
            raise ShareError("快照保留份数需在 1-100 之间")
        return {"id": sid, "name": name, "path": os.path.normpath(path),
                "access": access, "enabled": bool(row.get("enabled", True)),
                "archive_days": archive_days, "snapshot_hours": snapshot_hours,
                "snapshot_keep": snapshot_keep,
                "created_at": int(row.get("created_at") or time.time())}

    def _check_root(self, path: str) -> None:
        if not os.path.isdir(path):
            raise ShareError("目录不存在或不是文件夹")
        real = _norm(path)
        drive, tail = os.path.splitdrive(real)
        if not tail.strip("\\/"):
            raise ShareError("不能共享整个磁盘根目录")
        for bad in self._forbidden:
            if _inside(bad, real):
                raise ShareError("不能共享 Mozunitor 的状态目录或程序目录")
        if _is_reparse(path):
            raise ShareError("不能共享重解析点（符号链接/目录联接）")

    def _check_overlap(self, real: str, ignore_id: str = "") -> None:
        for share in self._shares:
            if share["id"] == ignore_id:
                continue
            if _inside(share["path"], real) or _inside(real, share["path"]):
                raise ShareError(f"与已有共享「{share['name']}」路径重叠")

    # ---------------------------------------------------------------- 查询
    def list(self) -> list[dict]:
        with self._lock:
            return [dict(s) for s in self._shares]

    def public_list(self) -> list[dict]:
        """给对端的目录：不含绝对路径，只给读取方需要的字段。"""
        with self._lock:
            rows = []
            for s in self._shares:
                if not s["enabled"]:
                    continue
                error = ""
                if not os.path.isdir(s["path"]):
                    error = "目录不存在"
                rows.append({"id": s["id"], "name": s["name"],
                             "access": s["access"], "error": error})
            return rows

    def get(self, sid: str) -> dict | None:
        with self._lock:
            for s in self._shares:
                if s["id"] == sid:
                    return dict(s)
        return None

    def has_enabled(self) -> bool:
        with self._lock:
            return any(s["enabled"] and os.path.isdir(s["path"]) for s in self._shares)

    # ---------------------------------------------------------------- 变更
    def add(self, name: str, path: str, access: str = "read",
            archive_days: int = 30, snapshot_hours: int = 24,
            snapshot_keep: int = 7) -> dict:
        with self._lock:
            row = self._clean({"id": secrets.token_hex(3), "name": name,
                               "path": path, "access": access,
                               "archive_days": archive_days,
                               "snapshot_hours": snapshot_hours,
                               "snapshot_keep": snapshot_keep}, check_path=True)
            self._check_overlap(_norm(row["path"]))
            self._shares.append(row)
            self._save()
            return dict(row)

    def update(self, sid: str, **fields) -> dict:
        with self._lock:
            for idx, old in enumerate(self._shares):
                if old["id"] != sid:
                    continue
                merged = dict(old)
                for key in ("name", "path", "access", "enabled",
                            "archive_days", "snapshot_hours", "snapshot_keep"):
                    if key in fields:
                        merged[key] = fields[key]
                row = self._clean(merged, check_path="path" in fields)
                self._check_overlap(_norm(row["path"]), ignore_id=sid)
                row["created_at"] = old.get("created_at") or row["created_at"]
                self._shares[idx] = row
                self._save()
                return dict(row)
        raise ShareError("没有这个共享")

    def remove(self, sid: str) -> bool:
        with self._lock:
            before = len(self._shares)
            self._shares = [s for s in self._shares if s["id"] != sid]
            if len(self._shares) == before:
                return False
            self._save()
            return True

    # ---------------------------------------------------------------- 解析
    def resolve(self, sid: str, rel: str) -> tuple[dict, str]:
        """把共享内相对路径解析为绝对路径；越界一律 :class:`ShareError`。"""
        share = self.get(sid)
        if share is None:
            raise ShareError("没有这个共享")
        if not share["enabled"]:
            raise ShareError("共享已停用")
        if not isinstance(rel, str):
            raise ShareError("路径不合法")
        if "\x00" in rel or "\\" in rel:
            raise ShareError("路径不合法")
        parts = [p for p in rel.split("/") if p]
        if any(p in (".", "..") for p in parts):
            raise ShareError("路径不合法")
        root = share["path"]
        target = os.path.normpath(os.path.join(root, *parts))
        real_root = _norm(root)
        real_target = _norm(target)
        if real_target != real_root and not real_target.startswith(real_root + os.sep):
            raise ShareError("路径越界")
        for bad in self._forbidden:
            if _inside(bad, real_target):
                raise ShareError("路径越界")
        if os.path.exists(target) and _is_reparse(target):
            raise ShareError("不支持重解析点")
        return share, target
