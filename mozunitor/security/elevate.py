"""以管理员身份重启面板：``ShellExecuteW("runas")`` 发起 UAC，带接管等待。"""
from __future__ import annotations

import ctypes
import os
import subprocess
import sys
from pathlib import Path

PROCESS_SYNCHRONIZE = 0x00100000
WAIT_OBJECT_0 = 0x00000000


def is_admin() -> bool:
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except (AttributeError, OSError):
        return False


def _command(extra: list[str]) -> tuple[str, str]:
    if getattr(sys, "frozen", False):
        exe = sys.executable
        args = list(extra)
    else:
        exe = sys.executable
        args = [str(Path(__file__).resolve().parents[2] / "app.py")] + list(extra)
    return exe, subprocess.list2cmdline(args)


def spawn_elevated(extra: list[str]) -> tuple[bool, str]:
    """发起 UAC 并启动提权实例；UAC 被拒时立即返回失败。"""
    exe, params = _command(extra)
    try:
        rc = ctypes.windll.shell32.ShellExecuteW(None, "runas", exe, params, None, 1)
    except (AttributeError, OSError) as exc:
        return False, f"无法发起提权：{type(exc).__name__}: {exc}"
    if rc <= 32:
        return False, "授权被取消或无法提权"
    return True, ""


def wait_pid_exit(pid: int, timeout: float = 20.0) -> bool:
    """等旧进程退出；进程不存在时直接返回 True。"""
    try:
        k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        handle = k32.OpenProcess(PROCESS_SYNCHRONIZE, False, int(pid))
    except (AttributeError, OSError, ValueError):
        return True
    if not handle:
        return True
    try:
        rc = k32.WaitForSingleObject(handle, int(max(0.0, timeout) * 1000))
        return rc == WAIT_OBJECT_0
    finally:
        k32.CloseHandle(handle)
