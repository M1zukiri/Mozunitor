#!/usr/bin/env python3
"""路径解析自测：开发/打包默认位置、环境变量覆盖与互斥量命名。"""

from __future__ import annotations

import importlib
import os
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import mozunitor.paths as paths  # noqa: E402

FAILS: list[str] = []
KEYS = ("MOZU_DATA_DIR", "MOZU_STATE_DIR", "MOZU_LOG_DIR",
        "MOZU_CONFIG", "MOZU_WEBVIEW_DIR", "MOZU_MUTEX")


def check(name: str, cond: bool, detail: str = "") -> None:
    print(("PASS " if cond else "FAIL ") + name + (f" — {detail}" if detail and not cond else ""))
    if not cond:
        FAILS.append(name)


def load(**env: str):
    for key in KEYS:
        os.environ.pop(key, None)
    os.environ.update(env)
    return importlib.reload(paths)


def restore(saved: dict[str, str | None], frozen, executable: str) -> None:
    for key, value in saved.items():
        if value is None:
            os.environ.pop(key, None)
        else:
            os.environ[key] = value
    if frozen is None:
        if hasattr(sys, "frozen"):
            del sys.frozen
    else:
        sys.frozen = frozen
    sys.executable = executable
    importlib.reload(paths)


def main() -> int:
    saved = {key: os.environ.get(key) for key in KEYS}
    saved_local = os.environ.get("LOCALAPPDATA")
    frozen = getattr(sys, "frozen", None)
    executable = sys.executable
    tmp = Path(tempfile.mkdtemp(prefix="mozu-paths-"))
    local = tmp / "local"
    os.environ["LOCALAPPDATA"] = str(local)
    try:
        p = load()
        dev = local / "Mozunitor" / "dev"
        check("开发：数据根落 LOCALAPPDATA", p.data_dir() == dev, str(p.data_dir()))
        check("开发：状态目录", p.state_dir() == dev / ".state", str(p.state_dir()))
        check("开发：日志目录", p.log_dir() == dev / "logs", str(p.log_dir()))
        check("开发：配置路径", p.config_path() == dev / "services.json", str(p.config_path()))
        check("开发：WebView 跟随数据根", p.webview_dir() == dev / "webview",
              str(p.webview_dir()))
        check("开发：互斥量带 -dev", p.mutex_name() == "Local\\MozunitorApp-dev",
              p.mutex_name())

        data = tmp / "data"
        p = load(MOZU_DATA_DIR=str(data))
        check("覆盖：数据根", p.data_dir() == data, str(p.data_dir()))
        check("覆盖：状态跟随", p.state_dir() == data / ".state", str(p.state_dir()))
        check("覆盖：日志跟随", p.log_dir() == data / "logs", str(p.log_dir()))
        check("覆盖：配置跟随", p.config_path() == data / "services.json",
              str(p.config_path()))
        check("覆盖：WebView 跟随", p.webview_dir() == data / "webview",
              str(p.webview_dir()))

        state = tmp / "state"
        p = load(MOZU_STATE_DIR=str(state))
        check("单项覆盖：状态目录", p.state_dir() == state, str(p.state_dir()))
        check("单项覆盖：数据根不受影响", p.data_dir() == dev, str(p.data_dir()))

        cfg = tmp / "cfg.json"
        log = tmp / "logs"
        view = tmp / "view"
        p = load(MOZU_CONFIG=str(cfg), MOZU_LOG_DIR=str(log), MOZU_WEBVIEW_DIR=str(view))
        check("单项覆盖：配置", p.config_path() == cfg, str(p.config_path()))
        check("单项覆盖：日志", p.log_dir() == log, str(p.log_dir()))
        check("单项覆盖：WebView", p.webview_dir() == view, str(p.webview_dir()))

        exe = tmp / "bin" / "Mozunitor.exe"
        sys.frozen = True
        sys.executable = str(exe)
        p = load()
        check("打包：数据根在 exe 旁", p.data_dir() == exe.parent, str(p.data_dir()))
        check("打包：状态在 exe 旁", p.state_dir() == exe.parent / ".state",
              str(p.state_dir()))
        check("打包：日志在 exe 旁", p.log_dir() == exe.parent / "logs", str(p.log_dir()))
        check("打包：配置在 exe 旁", p.config_path() == exe.parent / "services.json",
              str(p.config_path()))
        check("打包：WebView 保持 LOCALAPPDATA",
              p.webview_dir() == local / "Mozunitor" / "webview", str(p.webview_dir()))
        check("打包：互斥量不带 -dev", p.mutex_name() == "Local\\MozunitorApp",
              p.mutex_name())

        frozen_data = tmp / "frozen-data"
        p = load(MOZU_DATA_DIR=str(frozen_data))
        check("打包 + 覆盖：状态跟随覆盖", p.state_dir() == frozen_data / ".state",
              str(p.state_dir()))
        check("打包 + 覆盖：WebView 跟随覆盖",
              p.webview_dir() == frozen_data / "webview", str(p.webview_dir()))

        p = load(MOZU_MUTEX="Local\\MozuTest")
        check("覆盖：互斥量", p.mutex_name() == "Local\\MozuTest", p.mutex_name())
    finally:
        if saved_local is None:
            os.environ.pop("LOCALAPPDATA", None)
        else:
            os.environ["LOCALAPPDATA"] = saved_local
        restore(saved, frozen, executable)

    print(f"\n{len(FAILS)} failed" if FAILS else "\nall passed")
    return 1 if FAILS else 0


if __name__ == "__main__":
    raise SystemExit(main())
