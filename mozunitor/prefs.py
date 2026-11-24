"""本机界面偏好：只落 ``.state/app-prefs.json``，不进 ``services.json``。"""
from __future__ import annotations

import json
import os
from pathlib import Path

NAME = "app-prefs.json"
DEFAULTS = {"elevate_on_start": False, "start_in_background": True}


def path(state_dir: Path) -> Path:
    return Path(state_dir) / NAME


def load(state_dir: Path) -> dict:
    out = dict(DEFAULTS)
    try:
        raw = json.loads(path(state_dir).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return out
    if isinstance(raw, dict):
        for key in DEFAULTS:
            if isinstance(raw.get(key), bool):
                out[key] = raw[key]
    return out


def save(state_dir: Path, data: dict) -> None:
    out = dict(DEFAULTS)
    for key in DEFAULTS:
        if isinstance(data.get(key), bool):
            out[key] = data[key]
    target = path(state_dir)
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".tmp")
    tmp.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n",
                   encoding="utf-8")
    os.replace(tmp, target)
