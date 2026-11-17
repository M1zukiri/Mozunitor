"""WebDAV 单文件上限：读取注册表、经 UAC 授权后写入并重启 WebClient。

默认上限 50,000,000 字节由 Windows WebDAV 重定向器强制；只有管理员能改。
单 exe 形态下由本机程序用 ``ShellExecuteW("runas")`` 拉起自己的一个临时子进程
（``--webdav-limit-unlock``）完成写入，父进程只等状态文件，不要求用户敲命令。
"""
from __future__ import annotations

import ctypes
import json
import os
import subprocess
import sys
import time
from pathlib import Path

try:
    import winreg
except ImportError:                      # 非 Windows 上只用于单测导入
    winreg = None

PARAMS_KEY = r"SYSTEM\CurrentControlSet\Services\WebClient\Parameters"
VALUE_NAME = "FileSizeLimitInBytes"
DEFAULT_LIMIT = 50_000_000
UNLOCKED_LIMIT = 0xFFFFFFFF
ARG_FLAG = "--webdav-limit-unlock"
STATUS_NAME = "limit-unlock.json"
CREATE_NO_WINDOW = 0x08000000


def current_limit() -> int | None:
    """当前注册表值；读不到（非 Windows/无键）返回 None。"""
    if winreg is None:
        return None
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, PARAMS_KEY) as key:
            value, _kind = winreg.QueryValueEx(key, VALUE_NAME)
        return int(value)
    except (OSError, ValueError):
        return None


def is_admin() -> bool:
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except (AttributeError, OSError):
        return False


def unlocked() -> bool:
    limit = current_limit()
    return limit is not None and limit > DEFAULT_LIMIT


def apply_limit(limit: int = UNLOCKED_LIMIT) -> tuple[bool, str]:
    """写入上限并重启 WebClient；需要管理员。返回 (成功, 失败原因)。"""
    if winreg is None:
        return False, "当前平台不支持修改 WebClient 上限"
    if not is_admin():
        return False, "需要管理员授权才能修改 WebClient 文件大小上限"
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, PARAMS_KEY, 0,
                            winreg.KEY_SET_VALUE) as key:
            winreg.SetValueEx(key, VALUE_NAME, 0, winreg.REG_DWORD, int(limit))
    except (OSError, ValueError) as exc:
        return False, f"写入注册表失败：{type(exc).__name__}: {exc}"
    if current_limit() != int(limit):
        return False, "注册表写入后读回不一致"
    ok, message = restart_webclient()
    if not ok:
        return False, message
    return True, ""


def _service_state() -> str:
    try:
        proc = subprocess.run(["sc", "query", "WebClient"], capture_output=True,
                              text=True, errors="replace",
                              creationflags=CREATE_NO_WINDOW, timeout=15)
    except (OSError, subprocess.SubprocessError):
        return ""
    for line in (proc.stdout or "").splitlines():
        if "STATE" in line:
            return line.split(":", 1)[-1].strip().upper()
    return ""


def _wait_state(want: str, seconds: float) -> bool:
    deadline = time.time() + seconds
    while time.time() < deadline:
        if want in _service_state():
            return True
        time.sleep(0.3)
    return False


def restart_webclient() -> tuple[bool, str]:
    """重启 WebClient；重启会断开已有 WebDAV 映射，调用方负责重新挂载。"""
    try:
        subprocess.run(["sc", "stop", "WebClient"], capture_output=True, text=True,
                       errors="replace", creationflags=CREATE_NO_WINDOW, timeout=20)
        _wait_state("STOPPED", 15)
        subprocess.run(["sc", "start", "WebClient"], capture_output=True, text=True,
                       errors="replace", creationflags=CREATE_NO_WINDOW, timeout=20)
    except (OSError, subprocess.SubprocessError) as exc:
        return False, f"重启 WebClient 失败：{type(exc).__name__}: {exc}"
    if not _wait_state("RUNNING", 15):
        return False, "WebClient 没有回到运行状态"
    return True, ""


# ---------------------------------------------------------------- 提权子进程
def default_state_dir() -> Path:
    frozen = getattr(sys, "frozen", False)
    root = Path(sys.executable).resolve().parent if frozen else Path(__file__).resolve().parents[2]
    return Path(os.environ.get("MOZU_STATE_DIR") or (root / ".state"))


def status_path(state_dir: Path | None = None) -> Path:
    return (Path(state_dir) if state_dir else default_state_dir()) / "fileshare" / STATUS_NAME


def status_allowed(path: str, state_dir: Path | None = None) -> bool:
    """提权子进程只允许写自己状态目录下的固定文件，防止被本地进程当成任意写入口。"""
    try:
        return Path(path).resolve() == status_path(state_dir).resolve()
    except (OSError, ValueError):
        return False


def write_status(path: str | Path, payload: dict) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, target)


def read_status(path: str | Path) -> dict | None:
    try:
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return raw if isinstance(raw, dict) else None


def _command(status: Path) -> tuple[str, str]:
    if getattr(sys, "frozen", False):
        exe = sys.executable
        args = [ARG_FLAG, "--status", str(status)]
    else:
        exe = sys.executable
        app = Path(__file__).resolve().parents[2] / "app.py"
        args = [str(app), ARG_FLAG, "--status", str(status)]
    return exe, subprocess.list2cmdline(args)


def spawn_unlock(timeout_s: float = 150.0) -> tuple[bool, str]:
    """拉起重提权子进程并等它写状态文件；UAC 被拒时立即返回。"""
    target = status_path()
    try:
        target.unlink()
    except FileNotFoundError:
        pass
    exe, params = _command(target)
    try:
        rc = ctypes.windll.shell32.ShellExecuteW(None, "runas", exe, params, None, 0)
    except (AttributeError, OSError) as exc:
        return False, f"无法发起提权：{type(exc).__name__}: {exc}"
    if rc <= 32:
        return False, "授权被取消或无法提权"
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        payload = read_status(target)
        if payload is not None:
            ok = bool(payload.get("ok"))
            return ok, "" if ok else str(payload.get("error") or "解锁失败")
        time.sleep(0.3)
    return False, "等待授权超时"
