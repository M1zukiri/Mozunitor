# Android 迁移状态

更新时间：2026-11-27 21:40 +08:00

- 契约：D1–D6 已批准（`decisions.tsv` 第一行）。
- 主仓库：`***REMOVED***\Desktop\兴趣\Mozunitor`，分支 `feat/1.2-mesh`，顶提交 `532e595`
  （代码 `c4a20ad` + D6 文档提交）。
- 状态：**8 个 PR 全部合并**（101/105/102/106/103/104/106b/107/108），合并后 Python 六脚本与
  Android 构建均 exit 0。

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

## 合并后验证（`c4a20ad`）

- Python：`security_selftest`、`security_http_selftest`、`device_channel_selftest`、
  `device_sync_api_selftest`、`device_sync_selftest`、`fileshare_sync_selftest` 全部 exit 0。
- Android：`Y:\android\gradlew.bat :app:testDebugUnitTest :app:assembleDebug` BUILD SUCCESSFUL（260 tests）。

## 缺口与后续

- 冷启动 3.3–5.2 s（debug + SwiftShader + 无窗口），未达 brief 的 < 1.5 s；release/真机待测。
- 100 MiB 的 app 内进度未验（D3 无 WebDAV 共享）；引擎侧 D4 已实测 26.9 s。
- 401 后配对页列表不刷新（`PairViewModel` 不观察 `DeviceTokenStore`），留后续单元。
- SAF 共享根未做（缺 `documentfile` 依赖），共享根固定 `filesDir/bridge`；桌面无配对码 UI。
- `TlsFingerprint.matches()` 大小写敏感；`AuditLog` 不随 `MOZU_STATE_DIR` 走。
- 106b 已知限制（409 非原子、删除竞态 400、同目录重复冲突、冲突名带旧设备名）见 `DEVICE_API.md`。

## worktree 与构建盘

| 目录 | 分支 | 盘符 | 状态 |
| --- | --- | --- | --- |
| `..\Mozunitor-pr101` | pr/101 | `X:` | 已合并 |
| `..\Mozunitor-pr102` | pr/102 | `S:` | 已合并 |
| `..\Mozunitor-pr103` | pr/103 | `V:` | 已合并 |
| `..\Mozunitor-pr104` | pr/104 | `W:` | 已合并 |
| `..\Mozunitor-pr105` | pr/105 | — | 已合并 |
| `..\Mozunitor-pr106` | pr/106 | `T:` | 已合并 |
| `..\Mozunitor-pr106b` | pr/106b | — | 已合并 |
| `..\Mozunitor-pr107` | pr/107 | `U:` | 已合并 |
| `..\Mozunitor-pr108` | pr/108 | `Z:` | 已合并 |
| 主仓库 | feat/1.2-mesh | `Y:` | — |

合并后可清理 worktree 与 `subst` 盘（本次未清，留作回滚点）。

## 环境

- JDK 21：`***REMOVED***\.jdks\jdk21.0.13_1`；`ANDROID_HOME=***REMOVED***\AppData\Local\Android\Sdk`；
  emulator 37.3.10、system image `android-36;google_apis;x86_64` rev 7、AVD `mozu36`；WHPX 可用。
- 模拟器 `emulator-5554`（API 36，无窗口）：同一时刻只给一个单元用；装包互相覆盖，不要 `pm clear`。
- 工程路径含中文时 Gradle 8.13 test worker 会 `ClassNotFoundException`，一律 `subst` 到盘符后构建。
- JDK 25 作 `JAVA_HOME` 会让 Gradle 8.13 的 Kotlin DSL 抛 `IllegalArgumentException: 25.0.4.1`。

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

无。
