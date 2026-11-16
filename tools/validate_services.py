"""离线校验 services.json 的服务接入契约（interface v1）。

与后端加载/写回共用 ``mozunitor.services.contract`` 的同一份规则，错误文本带 JSON 路径，
供 Agent 直接定位到字段。

用法::

    python tools/validate_services.py [--config PATH]

退出码：0 = 全部通过；1 = 有错误或配置文件不可读。
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from mozunitor.services.contract import is_legacy, validate_config  # noqa: E402


def _utf8_stdio() -> None:
    """管道/重定向场景下也按 UTF-8 输出，避免中文按 locale 编码变成乱码。"""
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, OSError, ValueError):
            pass


def main(argv: list[str] | None = None) -> int:
    _utf8_stdio()
    parser = argparse.ArgumentParser(
        description="校验 services.json 的服务接入契约（services[].interface v1）")
    parser.add_argument("--config", default="services.json",
                        help="配置文件路径（默认 ./services.json）")
    args = parser.parse_args(argv)
    path = Path(args.config)

    try:
        raw = path.read_text(encoding="utf-8-sig")
    except OSError as e:
        print(f"[错误] 读不到配置 {path}：{e}", file=sys.stderr)
        return 1
    try:
        cfg = json.loads(raw)
    except json.JSONDecodeError as e:
        print(f"[错误] {path}: JSON 解析失败：{e}", file=sys.stderr)
        return 1

    entries = validate_config(cfg)
    services = cfg.get("services") if isinstance(cfg, dict) else None
    legacy_flags: list[bool] = []
    if isinstance(services, list) and len(services) == len(entries):
        legacy_flags = [is_legacy(svc) for svc in services]

    print(f"配置：{path}")
    failed = 0
    for idx, entry in enumerate(entries):
        ident = entry.get("id") or f"<第 {idx + 1} 个服务>"
        name = entry.get("name") or ""
        label = f"{ident}（{name}）" if name else ident
        errors = entry.get("errors") or []
        if errors:
            failed += 1
            print(f"\n[FAIL] {label}")
            for err in errors:
                print(f"  - {err}")
        else:
            note = ""
            if idx < len(legacy_flags) and legacy_flags[idx]:
                note = "  未声明 interface，按旧字段兼容"
            print(f"[ok]   {label}{note}")

    total = len(entries)
    if failed:
        print(f"\n{total} 个服务，{failed} 个未通过")
        return 1
    print(f"\n{total} 个服务全部通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
