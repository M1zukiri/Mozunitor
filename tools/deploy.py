#!/usr/bin/env python3
"""把构建产物部署到本机生产目录。

用法：python tools\\deploy.py [--exe 文件] [--target 目录] [--dry-run] [--prune] [--start]
默认取 Mozunitor-build\\dist 下最新产物，目标为 Desktop\\个人\\Mozunitor-prod。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from mozunitor import __version__  # noqa: E402

DIST = ROOT.parent / "Mozunitor-build" / "dist"
DEFAULT_TARGET = Path(os.environ.get("MOZU_DEPLOY_TARGET")
                      or (ROOT.parent.parent / "个人" / "Mozunitor-prod"))
DETACHED = 0x00000008 | 0x00000200 | 0x08000000


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest().upper()


def pick_source(exe: str | None) -> Path:
    if exe:
        return Path(exe).resolve()
    listed = DIST / f"Mozunitor-{__version__}.exe"
    if listed.exists():
        return listed
    candidates = sorted(DIST.glob("Mozunitor-*.exe"), key=lambda p: p.stat().st_mtime)
    if not candidates:
        raise SystemExit(f"找不到构建产物：{DIST}")
    return candidates[-1]


def verify_source(source: Path) -> str:
    if not source.exists():
        raise SystemExit(f"产物不存在：{source}")
    digest = sha256(source)
    side = source.with_name("sha256.txt")
    if side.exists():
        expected = side.read_text(encoding="utf-8").split()[0].upper()
        if expected != digest:
            raise SystemExit(f"SHA256 不一致：{source}")
    return digest


def stop_instance(target: Path, dry_run: bool) -> bool:
    ipc = target / ".state" / "app-ipc.json"
    if not ipc.exists():
        print("IPC 文件不存在，按未运行处理")
        return True
    try:
        info = json.loads(ipc.read_text(encoding="utf-8"))
        port = int(info["port"])
        pid = int(info.get("pid") or 0)
    except (OSError, ValueError, KeyError, TypeError):
        print(f"IPC 文件不可读，按未运行处理：{ipc}")
        return True
    if dry_run:
        print(f"[dry-run] 经 IPC 127.0.0.1:{port} 停止 pid={pid}")
        return True
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=3) as conn:
            conn.sendall(b"quit\n")
            conn.settimeout(3)
            reply = conn.recv(64).decode("utf-8", "replace").strip()
    except OSError as exc:
        raise SystemExit(f"无法通过 IPC 停止实例（{type(exc).__name__}: {exc}），"
                         "请先手动退出 Mozunitor") from exc
    if reply != "ok":
        raise SystemExit(f"IPC 返回异常：{reply!r}")
    for _ in range(30):
        if not ipc.exists():
            print("实例已退出")
            return True
        time.sleep(0.5)
    raise SystemExit("等待实例退出超时")


def prune(target: Path, keep: set[str], dry_run: bool) -> None:
    archive = target / "archive"
    for path in sorted(target.glob("Mozunitor-*.exe")):
        if path.name in keep:
            continue
        dest = archive / path.name
        print(f"{'[dry-run] ' if dry_run else ''}归档 {path.name} -> archive\\")
        if not dry_run:
            archive.mkdir(exist_ok=True)
            if dest.exists():
                dest.unlink()
            path.replace(dest)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--exe", help="指定构建产物")
    ap.add_argument("--target", default=str(DEFAULT_TARGET), help="生产目录")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--prune", action="store_true", help="把历史 exe 移入 archive")
    ap.add_argument("--start", action="store_true", help="部署完成后后台启动")
    args = ap.parse_args()

    source = pick_source(args.exe)
    digest = verify_source(source)
    target = Path(args.target).resolve()
    if not target.is_dir():
        raise SystemExit(f"生产目录不存在：{target}")
    if not (target / "services.json").exists():
        raise SystemExit(f"目标不像 Mozunitor 生产目录（缺 services.json）：{target}")

    current = target / "Mozunitor.exe"
    old_version = ""
    if (target / "VERSION.txt").exists():
        old_version = (target / "VERSION.txt").read_text(encoding="utf-8").strip()
    print(f"源   {source}  {digest[:16]}…")
    print(f"目标 {target}")
    print(f"版本 {old_version or '?'} -> {__version__}")

    if not stop_instance(target, args.dry_run):
        return 1

    backup = None
    if current.exists():
        backup = target / f"Mozunitor-{old_version or 'prev'}.exe"
        print(f"{'[dry-run] ' if args.dry_run else ''}回滚点 {backup.name}")
        if not args.dry_run:
            if backup.exists() and backup != current:
                backup.unlink()
            current.replace(backup)

    print(f"{'[dry-run] ' if args.dry_run else ''}复制 {source.name} -> Mozunitor.exe")
    if not args.dry_run:
        shutil.copy2(source, current)
        if sha256(current) != digest:
            raise SystemExit("复制后 SHA256 不一致")
        (target / "VERSION.txt").write_text(__version__ + "\n", encoding="utf-8")
        print(f"已写入 VERSION.txt = {__version__}")

    if args.prune:
        keep = {"Mozunitor.exe"}
        if backup is not None:
            keep.add(backup.name)
        prune(target, keep, args.dry_run)

    if args.start:
        cmd = target / "start-mozunitor.cmd"
        argv = ["cmd.exe", "/c", str(cmd)] if cmd.exists() else [str(current), "--background"]
        print(f"{'[dry-run] ' if args.dry_run else ''}启动 {argv[-1]}")
        if not args.dry_run:
            subprocess.Popen(argv, cwd=str(target), creationflags=DETACHED,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    print("完成")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
