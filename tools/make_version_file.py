"""由 mozunitor.__version__ 生成 PyInstaller 的 Windows 版本资源。

用法：python tools\\make_version_file.py [输出路径]
构建时传给 PyInstaller 的 --version-file，让 exe 属性里能直接看到版本。
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from mozunitor import __version__  # noqa: E402


def _tuple() -> tuple[int, int, int, int]:
    parts = re.findall(r"\d+", __version__)
    nums = [int(p) for p in parts[:4]]
    while len(nums) < 4:
        nums.append(0)
    return tuple(nums)  # type: ignore[return-value]


TEMPLATE = """VSVersionInfo(
  ffi=FixedFileInfo(
    filevers={nums},
    prodvers={nums},
    mask=0x3f,
    flags=0x0,
    OS=0x40004,
    fileType=0x1,
    subtype=0x0,
    date=(0, 0)
  ),
  kids=[
    StringFileInfo([
      StringTable('040904B0', [
        StringStruct('FileDescription', 'Mozunitor 服务监控面板'),
        StringStruct('FileVersion', '{version}'),
        StringStruct('InternalName', 'Mozunitor'),
        StringStruct('OriginalFilename', 'Mozunitor.exe'),
        StringStruct('ProductName', 'Mozunitor'),
        StringStruct('ProductVersion', '{version}')
      ])
    ]),
    VarFileInfo([VarStruct('Translation', [1033, 1200])])
  ]
)
"""


def main() -> int:
    target = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "temp" / "mozunitor_version.txt"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(TEMPLATE.format(nums=_tuple(), version=__version__),
                      encoding="utf-8")
    print(f"version={__version__} -> {target}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
