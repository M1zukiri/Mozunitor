"""盘符管理：``net use`` 调用、映射解析与挂载状态持久化。

只做纯函数与子进程调用，不碰 WebDAV 代理本身；盘符属于当前用户登录会话。
"""
from __future__ import annotations

import json
import os
import re
import subprocess
from pathlib import Path

CREATE_NO_WINDOW = 0x08000000

# net use 每行形如「状态  盘符:  远端  [网络列]」，状态列可能缺省或为中文。
_DRIVE_RE = re.compile(r"(?:^|\s)([A-Za-z]):\s+(\S+)")


def _letter(value) -> str:
    text = str(value or "").strip().rstrip(":").strip().upper()
    if len(text) != 1 or not ("A" <= text <= "Z"):
        raise ValueError("盘符必须是单个字母")
    return text


def _run_net(*args: str) -> subprocess.CompletedProcess:
    return subprocess.run(["net", *args], capture_output=True, text=True,
                          errors="replace", creationflags=CREATE_NO_WINDOW)


def _summary(proc: subprocess.CompletedProcess) -> str:
    text = (proc.stderr or "").strip() or (proc.stdout or "").strip()
    return text[-800:]


def mapping_url(letter, port, token) -> str:
    """``net use`` 使用的 UNC 地址（URL 本身不含盘符，letter 只做校验）。"""
    _letter(letter)
    return f"\\\\127.0.0.1@{int(port)}\\DavWWWRoot\\r\\{token}"


def parse_net_use(text) -> dict[str, str]:
    """从 ``net use`` 文本解析盘符到远端路径；容忍中英文表头与多余空格。"""
    mappings: dict[str, str] = {}
    for line in str(text or "").splitlines():
        match = _DRIVE_RE.search(line)
        if not match:
            continue
        remote = match.group(2)
        if not remote.startswith("\\\\"):
            continue
        mappings[match.group(1).upper()] = remote
    return mappings


def list_mappings() -> dict[str, str]:
    return parse_net_use(_run_net("use").stdout or "")


def map_drive(letter, port, token) -> tuple[bool, str]:
    try:
        drive = _letter(letter)
    except ValueError as exc:
        return False, str(exc)
    proc = _run_net("use", f"{drive}:", mapping_url(drive, port, token))
    if proc.returncode == 0:
        return True, ""
    return False, _summary(proc)


def unmap_drive(letter) -> tuple[bool, str]:
    try:
        drive = _letter(letter)
    except ValueError as exc:
        return False, str(exc)
    proc = _run_net("use", f"{drive}:", "/delete", "/y")
    if proc.returncode == 0:
        return True, ""
    return False, _summary(proc)


def load_mount(path) -> dict | None:
    target = Path(path)
    try:
        raw = json.loads(target.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if not isinstance(raw, dict):
        return None
    try:
        letter = _letter(raw.get("letter"))
        port = int(raw.get("port") or 0)
    except (TypeError, ValueError):
        return None
    token = str(raw.get("token") or "")
    if port <= 0 or not token:
        return None
    at = raw.get("at") or 0
    if not isinstance(at, (int, float)):
        at = 0
    return {"letter": letter, "port": port, "token": token,
            "readonly": bool(raw.get("readonly")), "at": at}


def save_mount(path, data) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, target)


def clear_mount(path) -> None:
    try:
        Path(path).unlink()
    except FileNotFoundError:
        pass
