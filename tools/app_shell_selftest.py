"""壳层回归：托盘图标只认双击，--background 只进托盘。

不建窗口：把 app 的 WIN 换成桩，只验点击判定与参数解析。
"""
from __future__ import annotations

import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import app  # noqa: E402

WM_LBUTTONUP = app.WM_LBUTTONUP
WM_RBUTTONUP = 0x0205
WM_NOTIFY = app.PYSTRAY_WM_NOTIFY
FAILS: list[str] = []


def check(name: str, cond: bool, detail: str = "") -> bool:
    enc = sys.stdout.encoding or "utf-8"
    line = f"  [{'PASS' if cond else 'FAIL'}] {name}" + (f"  {detail}" if detail else "")
    print(line.encode(enc, "replace").decode(enc, "replace"))
    if not cond:
        FAILS.append(name)
    return bool(cond)


class FakeWin:
    def __init__(self) -> None:
        self.shown = 0

    def show(self) -> None:
        self.shown += 1


class FakeTray:
    def __init__(self) -> None:
        self._message_handlers = {WM_NOTIFY: lambda w, l: "orig"}


def tray_checks() -> None:
    tray = FakeTray()
    app.WIN = FakeWin()
    app.log = lambda *_a, **_k: None
    app.tray_double_click(tray)
    handler = tray._message_handlers[WM_NOTIFY]
    handler(0, WM_LBUTTONUP)
    check("单击：不显示窗口", app.WIN.shown == 0, str(app.WIN.shown))
    handler(0, WM_LBUTTONUP)
    check("双击：显示一次", app.WIN.shown == 1, str(app.WIN.shown))
    handler(0, WM_LBUTTONUP)
    check("双击后再点一次：重新起算", app.WIN.shown == 1, str(app.WIN.shown))
    time.sleep(0.8)
    handler(0, WM_LBUTTONUP)
    check("超过双击时间：不显示", app.WIN.shown == 1, str(app.WIN.shown))
    check("右键：透传给 pystray", handler(0, WM_RBUTTONUP) == "orig")


def background_checks() -> None:
    code = ("import sys; sys.path.insert(0, %r); sys.argv=['app.py','--background'];"
            "import app; print(int(app.BACKGROUND), end='')" % str(ROOT))
    done = subprocess.run([sys.executable, "-c", code], cwd=str(ROOT),
                          capture_output=True, text=True, timeout=60)
    check("--background：解析为后台启动", done.stdout.strip() == "1",
          (done.stderr or done.stdout).strip()[:120])
    code = ("import sys; sys.path.insert(0, %r); sys.argv=['app.py'];"
            "import app; print(int(app.BACKGROUND), end='')" % str(ROOT))
    done = subprocess.run([sys.executable, "-c", code], cwd=str(ROOT),
                          capture_output=True, text=True, timeout=60)
    check("无参数：按前台启动", done.stdout.strip() == "0",
          (done.stderr or done.stdout).strip()[:120])


def main() -> int:
    print("=== app shell selftest (1.3.15 check) ===")
    tray_checks()
    background_checks()
    if FAILS:
        print(f"=== 存在失败（{len(FAILS)} 项失败）===")
        return 1
    print("=== 全部 PASS（0 项失败）===")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
