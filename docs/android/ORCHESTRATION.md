# Android 迁移 orchestration 记录

## 基线

- 源仓库：`***REMOVED***\Desktop\兴趣\Mozunitor`，分支 `feat/1.2-mesh`，起始提交 `5c12780`，
  当前顶提交 `6654e87`。
- 计划：`docs/PLAN-ANDROID.md`（本地不提交），契约 D1–D6 已获用户批准（见 `decisions.tsv` 第一行）。
- 决策流：`decisions.tsv`（repo 根，不提交）。
- 每个 PR 独立 worktree：`..\Mozunitor-pr<编号>`，分支 `pr/<编号>`，owner + 两个 verifier。

## 波次与合并顺序

波次 1：101/105 → 波次 2：102/106/107 → 波次 3：103/104 → 波次 4：108。

实际合并顺序（poteto：只合连续 PASS 的单元）：`101 → 105 → 102 → 106 → 103 → 104 → 106b → 107 → 108`。

依赖：101→102→103→104；105→106；101+105→107；106+107→108；106b 给 108 提供设备 API。

## 单元状态

| PR | worktree | 构建盘 | owner | 状态 |
| --- | --- | --- | --- | --- |
| 101 | `..\Mozunitor-pr101` | `X:` | `owner-pr101` | 已合并（`90f90c8`） |
| 105 | `..\Mozunitor-pr105` | — | `owner-pr105` | 已合并（`7f661e3`、`b94d9b5`） |
| 102 | `..\Mozunitor-pr102` | `S:` | `owner-pr102` | 已合并（`155ff80`） |
| 106 | `..\Mozunitor-pr106` | `T:` | `owner-pr106` | 已合并（`aeaecd0`） |
| 103 | `..\Mozunitor-pr103` | `V:` | `owner-pr103` | 已合并（`29c2faa`） |
| 104 | `..\Mozunitor-pr104` | `W:` | `owner-pr104` | 已合并（`defeef6`） |
| 106b | `..\Mozunitor-pr106b` | — | `owner-pr106b` | 已合并（`3a0f611`） |
| 107 | `..\Mozunitor-pr107` | `U:` | `owner-pr107b` | 已合并（`abde55e`） |
| 108 | `..\Mozunitor-pr108` | `Z:` | `owner-pr108` | 已合并（`c4a20ad`） |
| 109 | `..\Mozunitor-pr109` | `Q:` | `owner-pr109` | 已合并（`3e6dc64`） |
| 110 | 主仓库 `static/**` | — | `owner-pr110` | 已合并（`19dedad`） |
| 111 | `..\Mozunitor-pr111` | — | `owner-pr111` | 已合并（`95587e6`） |
| 112 | `..\Mozunitor-pr112` | `R:` | `owner-pr112` | 已合并（`0485573`） |
| 113 | `..\Mozunitor-pr113` | `S:` | `owner-pr113` | 已合并（`37fbb01`） |
| 114 | `..\Mozunitor-pr114` | `R:` | `owner-pr114` | 已合并（`3a6e76a`）；diff 两轮 + gate 模拟器补充取证，真机已补一轮 |
| 115 | `..\Mozunitor-pr115` | `R:` | `owner-pr115` | 已合并（`c036f83`）；diff 无 Blocker/High + gate PASS；root 补两处 Nit 与模拟器 commit 分支复验 |
| 116 | `..\Mozunitor-pr116` | `R:` | `owner-pr116` | 已合并（`c9a6176`）；diff PASS + gate PASS；root 判前景 42 dp 偏小，两轮放大后 13 倍收敛 |
| 117 | `..\Mozunitor-pr117` | `S:` | `owner-pr117` | 已合并（`eec62ee`）；diff 1 High（扫描窗口 3 s < 公告 10 s）+ 1 Medium 已修；gate 未回，模拟器注播全链路已验 |
| 118 | `..\Mozunitor-pr118` | `T:` | `owner-pr118` | 已合并（`63b2840`）；diff 1 High（大文件复制撞 90 s）+ 2 Medium 已修（硬链接 + 64 MiB 阈值 + 随机临时名 + size 校验） |
| 119 | `..\Mozunitor-pr119` | `U:` | `owner-pr119` | 已合并（`488a14f`）；diff 3 High 全是文档/注释未同步，已补；32 MiB 也改回帧 |
| 120 | `..\Mozunitor-pr120` | `T:` | `owner-pr120` | 已合并（`020998f`）；diff PASS（1 Medium 注入缝已由 `0d0f0ad` 修）；真机两轮配对同 id |
| 121 | `..\Mozunitor-pr121` | `U:` | `owner-pr121` | 已合并（`8918bf9`）；diff 2 High（残留名进清单、placed 后回滚）+ 3 Medium 已修（`25cd88b`） |
| 122 | `..\Mozunitor-pr122` | `V:` | `owner-pr122` | 已合并（`9840ff7`）；清单缓存 TTL 30 s → 5 s |

## 环境

- JDK 21：`***REMOVED***\.jdks\jdk21.0.13_1`（Corretto 21.0.13.1）。
- Android SDK：`***REMOVED***\AppData\Local\Android\Sdk`（build-tools 36.0.0、platforms 35/36）。
- emulator：37.3.10；system image `system-images;android-36;google_apis;x86_64` rev 7；AVD `mozu36`。
- 下载源：腾讯镜像 `https://mirrors.cloud.tencent.com/AndroidSDK/`（dl.google.com 约 320 KB/s、api.adoptium.net 约 65 KB/s 均不可用）。
- WHPX：`emulator -accel-check` 报 `WHPX(10.0.26100) is installed and usable`，无需重启。
- 模拟器 `emulator-5554` 已启动（`-no-window -no-audio -gpu swiftshader_indirect`，API 36）。
  **同一时刻只给一个单元用**；抢装 APK 会让别人的验收读到错误版本。
- 坑：工程路径含中文时 Gradle 8.13 test worker 报 ClassNotFoundException；用 `subst <盘符>: <worktree>` 后从盘符构建绕过。
- 坑：常驻 `ssh.exe` 隧道（历史上面板自带的 18090 → M1K 生产 8090 就是这种，1.3.14 起已移除）会占住端口，
  用该端口起的实例会被隧道截走流量，表现为「Host 不在允许列表」且响应里是对端节点 `m1zukiri`。
  起隔离实例前先 `Get-NetTCPConnection -LocalPort <port> -State Listen` 确认归属，端口被占就换（D3 用 18100/18543）。
- 坑：网络入口必须写在 `listen.network`（`listen.local` + `listen.network` 结构）；写在顶层 `network` 键会被忽略，
  `GET /api/security` 显示 `enabled=false, port=8443`。
- 坑：`Start-Process` 传环境变量不可靠，且 `-ArgumentList '/c', $cmd` 会把双层引号拆坏（实例会读默认配置起在 8090、
  日志出现「首次运行，请设置管理员口令」）。起实例用 `temp\d3\run.cmd`（ASCII 脚本，`%~dp0..\..` 定位仓库根）
  配 `Invoke-CimMethod Win32_Process Create`，脱离作业且不需要引号拼串。
- 坑：`cmd.exe /c "set VAR=value & ..."` 里 `&` 前的空格会并进变量值（`...\state `），`identity.ensure()` 建目录
  直接 `FileNotFoundError [WinError 3]`。必须 `set "VAR=value"&`。
- 坑：网络入口开启需要能判定网络类别；判定失败时日志报
  `[网络] 网络入口启动失败，仅保留本机入口：无法判定网络 127.0.0.1 的类别`，此时 HTTPS 不监听。
  加 `set "MOZU_NET_CATEGORY=Private"` 即可。
- 坑：模拟器进程与 D3 实例在会话中断（作业被杀）后会一起消失，`adb devices` 为空、18100 返回 000 就是这种情况；
  直接重起。
- 坑：`curl` 在 PowerShell 里被别名到 `Invoke-WebRequest`，且系统代理会吃掉回环请求；用 `curl.exe --noproxy '*'`。
  内联 `-d '{"..."}'` 会被 PowerShell 拆坏，改 `--data-binary '@C:\绝对路径\body.json'`。
- D3 隔离实例：`MOZU_CONFIG=<repo>\temp\d3\services.json`、`MOZU_STATE_DIR=<repo>\temp\d3\state`、
  `MOZU_NET_CATEGORY=Private`，HTTP 18100 / HTTPS 18543，node `D3-Live`，6 个服务（`demo1`–`demo5`、`demo-web`），
  静态网页 18096，admin 口令 `<test-pass>`。
  模拟器访问用 `adb reverse tcp:18543 tcp:18543` 后连 `https://127.0.0.1:18543`（`10.0.2.2` 不在 Host 允许集合里）。

## 真机（2026-11-28 起）

- 设备 `<phone>:<port>`（无线调试）：Redmi `23054RA19C`（pearl），Android 15 / API 35，arm64-v8a，
  1080x2460。`adb install -r` 装包，面板地址用 `adb reverse tcp:18543 tcp:18543` 后写 `https://127.0.0.1:18543`。
- 验证门：`tools/android_selftest.ps1`（自动 `subst` 空闲盘符、跑 `:app:testDebugUnitTest :app:assembleDebug`、
  打印 APK 大小与 SHA256）。本机只有 PowerShell 5.1，用
  `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools\android_selftest.ps1 -Worktree <dir>`。
- release 包：`Y:\android\gradlew.bat :app:assembleRelease -PabiSplit=true`（不传 `-PabiSplit` 出 universal 包；
  签名读 `android/keystore.properties`，缺文件时 release 未签名）。R8 首次会报
  `Missing class com.google.errorprone.annotations.CanIgnoreReturnValue`，已在 `proguard-rules.pro` 加 `-dontwarn`。
- 坑：MIUI 拦 `adb install`（`INSTALL_FAILED_USER_RESTRICTED`）：`verifier_verify_adb_installs`、
  `package_verifier_enable`、`install_non_market_apps`、`miui_optimization` 全改过无效，`pm install` 同样失败；
  真正的开关是开发者选项里的「USB 安装」——打开后仍需在手机上点一次安装确认，`adb install -r` 才会 Success。
- 坑（2026-11-29 定案）：release 包在 MIUI 上更稳的装法是
  `adb push <apk> /data/local/tmp/x.apk` → `adb shell pm install -r -i com.miui.packageinstaller /data/local/tmp/x.apk`；
  `pm install /sdcard/Download/x.apk` 会报 `Can't open file`（FUSE 权限）。
- **坑（重要）：`subst` 盘上 Gradle 增量可能产出缺类 dex**。合并 pr-113 后的 debug 包装上即
  `NoClassDefFoundError: com.mozunitor.app.core.device.ShareRootStore`（`AppContainer.kt:41`），
  `apkanalyzer dex packages` 显示该类只有 `C r` 无 `C d`，本地 APK 与设备 APK 哈希一致 → 包本身就缺类；
  构建只跑了 11/43 任务。修法与纪律：发版前一律 `--rerun-tasks`，并用 `apkanalyzer dex packages` 抽查新增类是 `C d`。
- release 装机结果：debug → release 签名不同，先 `adb uninstall com.mozunitor.app` 再装；
  装后 `versionName 0.1.0`、`primaryCpuAbi=arm64-v8a`、`am start -W` 322 ms（含 pr-113）／424 ms（pr-112）。
- 坑：release 包 `android:debuggable=false`，`run-as` 不可用，验证手机侧文件只能靠桌面任务 stats
  与手机「设备桥」页的「轮询 N 次 · 已执行 N 个任务」计数。
- 坑：该机 `keystore2` 报 `SECURE_HW_COMMUNICATION_FAILED` / `MiteeKeymint_ipc: Keystore trusted application is not connected`，
  `EncryptedSharedPreferences` 建不起来 → `CredentialStore` 与 `DeviceTokenStore` 都降级为内存，重启后需重输口令、重配设备。
  代码行为（明确提示 + 内存回落）正确，根因在设备系统。
- 坑：MIUI 下 `run-as` 写 app 私有目录与 `adb push` 后 `cp` 都被拒，无法从 host 在共享根造文件；
  debug 包只能验 write 方向，release 包连 `run-as` 都没有。
- 截图：`adb exec-out screencap` 在 PowerShell 里重定向会被编码破坏，改用
  `adb shell screencap -p /sdcard/x.png` + `adb pull`。
- Compose 表单自动化：`input text` 后键盘会压在按钮上，先 `input keyevent 61`（TAB）把焦点移出输入框，
  键盘收起后再按 `uiautomator dump` 的 bounds 点按钮。
- 坑：`logcat` 被第三方 app（抖音等）刷屏，按 `--pid=<app pid>` 过滤；`$pid` 是 PowerShell 只读自动变量，别用作变量名。

## 已知 gap（不阻塞合并，需记录）

- pr-101 perf：debug 包在模拟器上冷启动 3.3–3.8 s，未达「< 3 s」目标；release/真机已达标（322 ms）。
- 通道 401 或 403 `E_DEVICE` 后 `DeviceBridge` 只停通道、不清令牌：已由 pr-111 修（`_rejected` 记录 + 删令牌 + 卡片「令牌失效」）。
- 真机 read 方向已由 pr-113 补验（SAF `mozu-share`，7 文件 3,145,931 B 哈希一致）；私有根 read 只有单测/selftest。
- `TlsFingerprint.matches()` 大小写敏感（`TlsFingerprint.kt:30-31`）。
- 106b：设备 API 的 409 判定非原子、任务删除竞态回 400、同目录多任务冲突重复、冲突文件名可能含旧设备名。
- `_apply_conflict` 中途暂停时少计已推字节（统计口径）。
- 测试写日志：`AuditLog` 固定写 `<ROOT>/logs/security.jsonl`，不随 `MOZU_STATE_DIR` 走。
- pr-113：SAF `move` 成功路径与临时文件清理无 JVM 单测（需 Robolectric）；SAF 覆盖写非原子（失败留 `.mozu-move-<随机>`）；
  切换接收目录会中断在途 op；provider mtime 精度（MIUI 秒级）未测。
- pr-113 perf 口径：契约「1 MiB ≤1.5 s」按单次 read op；任务级端到端 1 MiB 1.89 s、8 MiB 8.76 s（`adb pull` 8 MiB 2.46 s）。
- 设备 id 漂移：该机 Keystore 不可用，进程重启后需重配、得到新 `dev_*`，旧任务停在 `waiting`（非缺陷）。
- 后台长轮询耗电未测（mid）。
- pr-114：切根后桌面 base 不重置会静默删本地文件（模拟器实测 4→3 文件；设备端切根只清自己的墓碑/快照，
  桌面无对应信号；建议 `manifest` 带共享根标识、变化时该轮只建基线不做删除）。
- pr-114：删除后 5 秒内 `run` 仍可能读旧清单（pr-122 已把 TTL 从 30 s 缩到 5 s），`stats` 不变、无 error/`waiting_reason`；本地写走 `touch()` 立即清缓存。
- pr-114：`limit=0` 实现当缺省 2000，契约写 1..5000 越界 `E_LIMIT`，需择一改一侧。
- pr-114：真机端到端一轮已于 2026-11-29 14:29–14:33 补跑（`<phone>:<port>`）：删 `beta.txt` → `deletes:1` 且 `bytes_out` 不变、
  新增 `delta.txt` → `bytes_in:6`；切根复现删除得 `deletes:4`。方案已定 C（切根时询问是否搬运）。
- pr-114：设备桥页填完配对码后软键盘遮住「配对」按钮，必须先按返回键收键盘；UI 自动化会误打到键盘（mid）。
- pr-114：`TombstoneStore.page()` 整读整解无缓存（20 万条 365 ms、`record` 706 ms）；首轮只写快照、不追认历史删除。
- pr-115：`stale` 无过期入口（本地删除或改名该路径后记录残留，同路径新文件要等远端出现同名才解冻）。
- pr-115：SAF provider 暂不可用时 `ShareRootStore.backend()` 回落内部存储并报 `root="internal"`，
  桌面会看到一次根变化（方向更安全，但该轮文件会进 `stale`）；改动前同一路径直接 `delete_local`。
- pr-115：切根当轮只改写 `delete_local`，带 `conflict=True` 的 push 仍会发出（保留用户主动修改，与非改动的搬运不同）。
- pr-115：`_call` 生产路径（`device_channel.py:524`）零 Python 覆盖（假客户端走 `request` 分支）；
  `ShareRootStore` 两阶段与 `SettingsViewModel` 无自动测试（无 Robolectric/Compose UI 基建）。
- pr-115：真机 fresh 两轮 + carry 桌面重传已于 2026-11-29 17:07–17:19 补跑（`<phone>:<port>`）：fresh 两轮 `stale=[alpha,beta]`、`bytes_out` 停在 31；carry 轮 `bytes_out` 31→62、SAF 根出现两文件、`deletes:0`。
- pr-115：切根瞬间桌面那一轮会停在 `scanning` 60–90 s（桥 restart 后客户端重建 + 90 s 超时），随后自动完成；UI 上表现为「已切换但状态一会儿不动」。
- `MockWebServer` 按「请求序号」分派的用例在全量并发下 flaky：首个 poll 偶发 IO 失败后 dispatcher 永远给 403，op 永不执行。按请求体形状分派（poll 含 `"channel"`、回报含 `"op_id"`）后稳定；`DeviceChannelClientTest` 的 403 用例即此。
- 桌面端 1.3.16 新增 `sync_pause` op（`protocol.py:217,220`、`device_channel.py:592`），Android 未实现；桌面 `sync.py:779-780` 捕获 `FileshareError` 后按未暂停处理，只让「节点对暂停」在手机上不生效，低风险已记 `STATUS.md`。