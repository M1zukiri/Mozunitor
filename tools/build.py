#!/usr/bin/env python3
"""构建单文件 exe，产物落到源码仓库同级的 Mozunitor-build。

用法：python tools\\build.py [--out 目录]
产物：<out>\\dist\\Mozunitor-<版本>.exe 与同目录 sha256.txt。
"""

from __future__ import annotations

import argparse
import hashlib
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from mozunitor import __version__  # noqa: E402

DEFAULT_OUT = ROOT.parent / "Mozunitor-build"
EXCLUDES = ("PyQt5", "PyQt6", "pygame", "tkinter", "matplotlib", "numpy", "pandas", "scipy")


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest().upper()


def run(cmd: list[str], cwd: Path) -> None:
    print("+ " + " ".join(cmd))
    subprocess.run(cmd, cwd=str(cwd), check=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(DEFAULT_OUT), help="构建根目录")
    args = ap.parse_args()

    out = Path(args.out).resolve()
    dist, work, spec, meta = (out / "dist", out / "work", out / "spec", out / "meta")
    out.mkdir(parents=True, exist_ok=True)
    for directory in (work, spec):
        if directory.exists():
            print(f"清理 {directory}")
            shutil.rmtree(directory)
    dist.mkdir(parents=True, exist_ok=True)
    meta.mkdir(parents=True, exist_ok=True)
    for old in dist.glob("Mozunitor-*.exe"):
        print(f"移除旧产物 {old}")
        old.unlink()
    (dist / "sha256.txt").unlink(missing_ok=True)

    icon = meta / "mozunitor.ico"
    version_file = meta / "mozunitor_version.txt"
    # --svg 也指到 meta，避免构建过程改写仓库里的 static/icon.svg。
    run([sys.executable, str(ROOT / "tools" / "make_icon.py"),
         "--svg", str(meta / "icon.svg"), "--ico", str(icon)], ROOT)
    run([sys.executable, str(ROOT / "tools" / "make_version_file.py"),
         str(version_file)], ROOT)

    cmd = [
        sys.executable, "-m", "PyInstaller", "--noconfirm", "--clean", "--onefile",
        "--windowed", "--name", "Mozunitor",
        "--distpath", str(dist), "--workpath", str(work), "--specpath", str(spec),
        "--version-file", str(version_file), "--icon", str(icon),
        "--add-data", f"{ROOT / 'static'};static",
        "--add-data", f"{ROOT / 'tools'};tools",
        "--add-data", f"{ROOT / 'services.example.json'};.",
    ]
    for name in EXCLUDES:
        cmd += ["--exclude-module", name]
    cmd.append(str(ROOT / "app.py"))
    run(cmd, ROOT)

    built = dist / "Mozunitor.exe"
    if not built.exists():
        print(f"构建失败：找不到 {built}")
        return 1
    target = dist / f"Mozunitor-{__version__}.exe"
    if target.exists():
        target.unlink()
    built.replace(target)
    digest = sha256(target)
    (dist / "sha256.txt").write_text(f"{digest}  {target.name}\n", encoding="utf-8")

    print(f"\n版本 {__version__}")
    print(f"产物 {target}")
    print(f"大小 {target.stat().st_size} 字节")
    print(f"SHA256 {digest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
