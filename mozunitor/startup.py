"""开机自启：启动目录里的 ``Mozunitor.lnk``。

自启命令按当前程序形态写：单文件 exe 指向自身，源码运行指向 ``app.py``；
「后台启动」开启时带 ``--background``，登录后只进托盘、不建可见窗口。
"""
from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

NAME = "Mozunitor.lnk"
CREATE_NO_WINDOW = 0x08000000


def folder() -> Path:
    override = os.environ.get("MOZU_STARTUP_DIR")
    if override:
        return Path(override)
    base = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
    return Path(base) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"


def path() -> Path:
    return folder() / NAME


def enabled() -> bool:
    return path().exists()


def command(background: bool) -> tuple[str, str, str]:
    """返回 (目标, 参数, 工作目录)。"""
    extra = " --background" if background else ""
    if getattr(sys, "frozen", False):
        exe = Path(sys.executable).resolve()
        return str(exe), extra.strip(), str(exe.parent)
    app = Path(__file__).resolve().parents[1] / "app.py"
    exe = Path(sys.executable)
    if exe.name.lower() == "python.exe" and exe.with_name("pythonw.exe").exists():
        exe = exe.with_name("pythonw.exe")
    return str(exe), f'"{app}"{extra}', str(app.parent)


def apply(enable: bool, background: bool) -> tuple[bool, str]:
    """写入或删除自启快捷方式；返回 (成功, 错误)。"""
    if os.name != "nt":
        return False, "仅 Windows 支持开机自启"
    if enable and os.environ.get("MOZU_NO_AUTOSTART"):
        return False, "测试环境禁用了开机自启"
    link = path()
    try:
        if not enable:
            link.unlink(missing_ok=True)
            return True, ""
        link.parent.mkdir(parents=True, exist_ok=True)
        target, args, work = command(background)
        script = (
            "$s=(New-Object -ComObject WScript.Shell).CreateShortcut('" + _quote(link) + "');"
            "$s.TargetPath='" + _quote(target) + "';"
            "$s.Arguments='" + _quote(args) + "';"
            "$s.WorkingDirectory='" + _quote(work) + "';"
            "$s.IconLocation='" + _quote(target) + ",0';"
            "$s.Save()"
        )
        done = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
            capture_output=True, text=True, errors="replace", timeout=30,
            creationflags=CREATE_NO_WINDOW)
    except (OSError, subprocess.SubprocessError) as exc:
        return False, f"{type(exc).__name__}: {exc}"
    if done.returncode != 0:
        detail = (done.stderr or done.stdout or "").strip().splitlines()
        return False, detail[-1] if detail else f"powershell 返回 {done.returncode}"
    return True, ""


def _quote(value) -> str:
    return str(value).replace("'", "''")
