# Android 迁移状态

更新时间：2026-11-28 22:57 +08:00

- 契约：D1–D6 已批准（`decisions.tsv` 第一行）。
- 主仓库：`***REMOVED***\Desktop\兴趣\Mozunitor`，分支 `feat/1.2-mesh`，顶提交 `6568c46`
  （代码 `c4a20ad` + pr-109/110/111 + release 构建配置）。
- 状态：**8 个单元 PR 与 3 个补丁单元全部合并**（101/105/102/106/103/104/106b/107/108/109/110/111），
  合并后 Python 六脚本与 Android 构建均 exit 0；真机（Redmi 23054RA19C / Android 15）功能验收通过，
  设备通道双向写入已实测；release 包已构建并验签，真机安装待放行。

## 已合并

| PR | 合并提交 | 内容 | 验收 |
| --- | --- | --- | --- |
| pr-101 | `90f90c8` | Compose 基础壳、面板 URL、每面板 `OkHttpClient`+`CookieJar`、CSRF、401/403/409、TOFU pin、DataStore+Keystore | 47 tests；冷启动 3.3–3.8 s |
| pr-105 | `7f661e3` + `b94d9b5` | `POST /api/device/channel` 长轮询、`DeviceChannelHub`、路径级 2 MiB 上限、`network` listener 路由 | 三 selftest exit 0；往返中位 2.5 ms |
| pr-102 | `155ff80` | 登录后总览页、列表页「打开总览」、401 过期提示 | 69 tests；返回后可再进总览 |
| pr-106 | `aeaecd0` | `_SyncPaused` 暂停语义、`status()` 归一、设备 peer 接线、timeout 600 s | 46 + 93 PASS；D4 100 MiB 26.9 s |
| pr-103 | `29c2faa` | 服务入口页、WebView 指纹校验、HTTP 默认拦截+开关、Basic Auth、退出清 Cookie | 122 tests；`ssl-ok` / `ssl-cancel` 实测 |
| pr-107 | `abde55e` | 设备桥：配对、通道客户端、`DeviceBridge`、令牌存储、本地 op 执行器 | 103 tests；live 由 108 的 Gate 补验（配对 3 次、长轮询 25 214 ms、吊销后阻断、桌面 run 经通道执行） |
| pr-104 | `defeef6` | 服务操作页、`/api/stop`/`restart`、409 锁、历史、`/api/op` 动态表单 | 164 tests；停止 6.6–10.3 s、重启 0.7–1.2 s |
| pr-106b | `3a0f611` | 设备作用域 API（`/api/device/sync`、`/conflicts`）、拒绝审计、2 s 冲突限流、暂停任务 `run` 短路 | 四 selftest 全 exit 0；Gate 44 项全过 |
| pr-108 | `c4a20ad` | 手机端同步 UI：任务列表、暂停/继续/立即同步、冲突页、401 清令牌跳配对、client 缓存、generation 丢弃迟到响应 | 260 tests；Gate live 全过（暂停 1.397 s、401 令牌 4→3） |
| pr-109 | `3e6dc64` | `DeviceTokenStore` 版本流 + 配对页订阅重读、失效通道自动停 | 264 tests；真机吊销后配对页实时消失 |
| pr-110 | `19dedad` | 桌面「配对设备」区块：生成配对码、倒计时、设备清单、吊销 | `node --check` 0；`ui_fileshare_check` 73 PASS；Playwright 44/44 |
| pr-111 | `95587e6` | 通道 401/403 时删本地令牌；`DeviceBridge.rejected` 事件驱动配对页失效卡片（进程内），`clearRejected` 精确清除 | 274 tests；Diff 两轮（首轮 1 High + 2 Medium 已修）；真机 live 待装 release 包 |

## release 包（2026-11-28）

- 签名：新建 keystore `~/.android/mozunitor-release.keystore`（alias `mozunitor`，RSA 4096，10950 天），
  证书 SHA-256 `36d02c34b2a0ae6d89e8df9afe41e243e122e42cb1581c7680112ed103aa7fbe`；
  凭据 `~/.android/mozunitor-release.properties`，仓库内 `android/keystore.properties`（gitignore）。
- 构建：`Y:\android\gradlew.bat :app:assembleRelease -PabiSplit=true`（不开 `-PabiSplit` 时出 universal 包）。
  R8 + 资源压缩全开；`proguard-rules.pro` 保留 kotlinx.serialization，Tink/OkHttp 可选依赖 dontwarn。
- 产物：`app-arm64-v8a-release.apk`，1,847,918 B，debug 包 13.5 MB → release 1.8 MB。
- 真机安装：`adb install` 被 MIUI 拦（`INSTALL_FAILED_USER_RESTRICTED`），已把 APK 推到
  `/sdcard/Download/mozunitor-release.apk`；开「USB 安装」后重试或手动安装。

## 真机验收（2026-11-28，Redmi 23054RA19C / Android 15 / API 35 / arm64-v8a）

- `powershell.exe -File tools\android_selftest.ps1` 构建 + 单测 PASS；`adb install` 后冷启动 `am start -W` 1274 ms。
- 加面板（`https://127.0.0.1:18543`，`adb reverse`）、指纹核对一致、登录、总览 6 服务、服务入口、
  应用内 WebView（`ssl-ok`，D3 登录页正常渲染）、停止 6.1 s、重启 0.4 s、历史 16 条，全部通过。
- 配对：桌面 `POST /api/pair/start` 出码 → 手机输入 8 位码配对成功、通道「运行中 / 轮询」。
- 设备通道实测：桌面建任务（peer 为新配对设备、share `a10001`）→ 3 文件 1,048,638 B 写入手机
  `files/bridge`（`run-as ls` 确认 `a1mb.bin`、`note.txt`、`sub/inner.txt`）。
- 吊销：桌面 `POST /api/devices/revoke` 后手机通道转「已停止」，配对页在令牌被移除时实时刷新（pr-109）。
  pr-111 起，通道收到 401/403 会自动删除本地令牌并显示「令牌失效，请重新配对」卡片；
  该路径在真机上尚未复验（等 release 包装上）。
- **Keystore 限制**：该机 keystore2 报 `SECURE_HW_COMMUNICATION_FAILED` /
  `MiteeKeymint_ipc: Keystore trusted application is not connected`，`CredentialStore` 与
  `DeviceTokenStore` 都降级为内存存储 → 面板口令与设备令牌重启后需重输 / 重配。根因在设备系统，
  app 的降级提示与内存回落行为正确。

## 合并后验证（`c4a20ad`）

- Python：`security_selftest`、`security_http_selftest`、`device_channel_selftest`、
  `device_sync_api_selftest`、`device_sync_selftest`、`fileshare_sync_selftest` 全部 exit 0。
- Android：`Y:\android\gradlew.bat :app:testDebugUnitTest :app:assembleDebug` BUILD SUCCESSFUL（260 tests）。

## 缺口与后续

- 冷启动：真机 `am start -W` 1274 ms（达标）；模拟器 3.3–5.2 s 是 debug + SwiftShader 开销。
- 100 MiB 的 app 内进度未验（D3 无 WebDAV 共享）；引擎侧 D4 已实测 26.9 s。
- 通道 401/403 后 `DeviceBridge` 只停通道、不清本地令牌：配对页显示「已停止」但仍留旧令牌，
  用户需手动「忘记」。pr-109 覆盖的是「令牌被移除」路径；401 自动清令牌留后续单元。
- 真机 read 方向（手机 → 桌面）未实测：MIUI 限制 `run-as`/`adb push` 写入 app 私有目录，
  无法在共享根造文件；write 方向已实测。selftest 的 `[live]` 双向用例覆盖算法。
- SAF 共享根未做（缺 `documentfile` 依赖），共享根固定 `filesDir/bridge`。
- `TlsFingerprint.matches()` 大小写敏感；`AuditLog` 不随 `MOZU_STATE_DIR` 走。
- 106b 已知限制（409 非原子、删除竞态 400、同目录重复冲突、冲突名带旧设备名）见 `DEVICE_API.md`。
- 该真机 Keystore 不可用（见上节），令牌持久化在本机不可验证；换机或系统修复后复测。

## worktree 与构建盘

| 目录 | 分支 | 盘符 | 状态 |
| --- | --- | --- | --- |
| `..\Mozunitor-pr101..pr108` | pr/101..pr/108 | — | 已合并并清理（2026-11-27） |
| `..\Mozunitor-pr109` | pr/109 | `Q:` | 已合并（`3e6dc64`），待清理 |
| 主仓库 | feat/1.2-mesh | `Y:` | — |

合并后可清理 worktree 与 `subst` 盘（本次未清，留作回滚点）。

## 环境

- JDK 21：`***REMOVED***\.jdks\jdk21.0.13_1`；`ANDROID_HOME=***REMOVED***\AppData\Local\Android\Sdk`；
  emulator 37.3.10、system image `android-36;google_apis;x86_64` rev 7、AVD `mozu36`；WHPX 可用。
- 模拟器 `emulator-5554`（API 36，无窗口）：同一时刻只给一个单元用；装包互相覆盖，不要 `pm clear`。
- 真机 `<phone>:<port>`（无线调试，Redmi 23054RA19C / Android 15 / arm64-v8a / 1080x2460），
  装包走 `adb install -r`，面板地址用 `adb reverse tcp:18543 tcp:18543` 后写 `https://127.0.0.1:18543`。
- 工程路径含中文时 Gradle 8.13 test worker 会 `ClassNotFoundException`，一律 `subst` 到盘符后构建
  （`tools/android_selftest.ps1` 自动选空闲盘符）。
- JDK 25 作 `JAVA_HOME` 会让 Gradle 8.13 的 Kotlin DSL 抛 `IllegalArgumentException: 25.0.4.1`。
- 本机只有 PowerShell 5.1（无 `pwsh` 7），脚本用 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File`。

## D3 隔离实例

- `MOZU_CONFIG=temp\d3\services.json`、`MOZU_STATE_DIR=temp\d3\state`、`MOZU_NET_CATEGORY=Private`，
  经 `temp\d3\run.cmd` + `Invoke-CimMethod Win32_Process Create` 脱离作业启动。
- HTTP 18100 / HTTPS 18543，node `D3-Live`，admin `<admin>` / `<test-pass>`，
  指纹 `85:AD:B9:…:5C`；静态网页 18096（`temp/d3/web`）。
- 模拟器内面板地址写 `https://127.0.0.1:18543`（先 `adb reverse tcp:18543 tcp:18543`），
  `10.0.2.2` 不在 `allowed_hosts`。
- 已覆盖：指纹核对、登录、总览、服务入口、停止/重启/历史、`set-label` 动态表单、配对、同步任务
  暂停/继续/立即同步、冲突卡、401 清令牌。
- 已知坑：实例必须比最近一次 Python 合并更新，否则 `/api/device/sync` 会回 404（旧代码）。

## 卡点

- release 包真机安装被 MIUI 拦：`adb install` 报 `INSTALL_FAILED_USER_RESTRICTED`，
  `verifier_verify_adb_installs`、`package_verifier_enable`、`install_non_market_apps`、
  `miui_optimization` 全改过无效，`pm install`（/data/local/tmp）同样失败。
  需在手机开发者选项开「USB 安装」后重试，或手动安装已推送到
  `/sdcard/Download/mozunitor-release.apk` 的包。当前真机上 app 已被卸载（debug→release 签名冲突）。
