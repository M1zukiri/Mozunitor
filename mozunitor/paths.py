"""程序目录与可写数据目录的解析。

源码运行时数据默认落 ``%LOCALAPPDATA%\\Mozunitor\\dev``，打包版沿用便携形态、
落在 exe 旁边；所有目录都可用 ``MOZU_*`` 环境变量覆盖，验收脚本据此隔离实例。
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

APP_NAME = "Mozunitor"
FROZEN = bool(getattr(sys, "frozen", False))


def program_dir() -> Path:
    """程序根：打包后是 exe 所在目录，源码运行是仓库根。"""
    if FROZEN:
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parents[1]


def _local_appdata() -> Path:
    return Path(os.environ.get("LOCALAPPDATA") or (Path.home() / "AppData" / "Local"))


def data_dir() -> Path:
    """可写数据根：MOZU_DATA_DIR > 打包版 exe 旁 > LOCALAPPDATA\\Mozunitor\\dev。"""
    override = os.environ.get("MOZU_DATA_DIR")
    if override:
        return Path(override).expanduser()
    if FROZEN:
        return program_dir()
    return _local_appdata() / APP_NAME / "dev"


def state_dir() -> Path:
    override = os.environ.get("MOZU_STATE_DIR")
    return Path(override).expanduser() if override else data_dir() / ".state"


def log_dir() -> Path:
    override = os.environ.get("MOZU_LOG_DIR")
    return Path(override).expanduser() if override else data_dir() / "logs"


def config_path() -> Path:
    override = os.environ.get("MOZU_CONFIG")
    return Path(override).expanduser() if override else data_dir() / "services.json"


def webview_dir() -> Path:
    override = os.environ.get("MOZU_WEBVIEW_DIR")
    if override:
        return Path(override).expanduser()
    # 打包版的 WebView 缓存保持既有位置；开发版跟随数据根，避免写进程目录。
    if FROZEN and not os.environ.get("MOZU_DATA_DIR"):
        return _local_appdata() / APP_NAME / "webview"
    return data_dir() / "webview"


def mutex_name() -> str:
    override = os.environ.get("MOZU_MUTEX")
    if override:
        return override
    # 开发实例与已安装实例各用一把锁，两边可以同时运行。
    return "Local\\MozunitorApp" if FROZEN else "Local\\MozunitorApp-dev"
