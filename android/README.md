# Mozunitor Android

Kotlin（Compose Material 3）客户端，登录桌面面板后看总览、进服务入口、执行停止/重启/op、
配对桌面设备做双向文件同步。与桌面共用同一套 HTTP API，没有独立的 Android 后端。

## 环境

| 项 | 值 |
| --- | --- |
| JDK | 21（`JAVA_HOME`；JDK 25 会让 Gradle 8.13 的 Kotlin DSL 在 `JavaVersion.parse` 抛 `IllegalArgumentException: 25.0.4.1`） |
| Android SDK | compileSdk / targetSdk 36，minSdk 26，build-tools 36.0.0 |
| Gradle / AGP / Kotlin | 8.13 / 8.10.x / 2.1.x，Compose BOM 2025.05.x，OkHttp 4.12.x |
| 模拟器 | API 36 x86_64（AVD `mozu36`），`emulator -accel-check` 应报 WHPX 可用 |

**工程路径含中文时 Gradle 8.13 的 test worker 会 `ClassNotFoundException`**，先把 `android` 目录
junction 到纯 ASCII 路径（`New-Item -ItemType Junction -Path C:\mz117 -Target <worktree>\android`），
再从 `C:\mz117` 构建；`subst` 盘符在部分机器上仍会被 Gradle 解析回物理路径。

```powershell
$env:JAVA_HOME='***REMOVED***\.jdks\jdk21.0.13_1'
$env:ANDROID_HOME='***REMOVED***\AppData\Local\Android\Sdk'
***REMOVED***\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

产物：`android/app/build/outputs/apk/debug/app-debug.apk`。

## 结构

```
app/src/main/java/com/mozunitor/app/
  core/        注入容器、网络（每面板 OkHttpClient + CookieJar、CSRF、TOFU pin）、
               auth、model（PanelUrl/ApiError）、security（PinnedTrustManager）、
               discovery（38090 广播接收与候选表）、
               device（配对、通道客户端、令牌存储、本地 op 执行器）
  feature/     login、panels、overview、links、ops、pair、settings、sync
```

- `AppContainer` 手写单例注入，不引 Hilt/Koin。
- 每个面板一套 `OkHttpClient` + `CookieJar`；登录 `POST /api/session/login` 保存 `csrf`，
  非安全方法带 `X-Mozunitor-CSRF`。
- 错误语义：`401` 清会话并跳登录/配对；`403` 区分 CSRF 与权限；`409` 是重启锁（显示服务端原句）。
- TLS 只认 TOFU SHA-256 叶子指纹，指纹在 `/api/security` 的 `network.tls_fingerprint`（不是顶层）。
- WebView 只让「HTTPS + 与面板同 host」在主框架内导航（不看端口，`fwd_port` 转发页要用）；
  Basic Auth 与 SSL 放行按端口全等；退出页面清 Cookie 与 WebStorage。

## 图标

启动器图标位图在 `app/src/main/res/mipmap-*`，由桌面仓库的 `static/icon.svg` 离线生成：16 px
像素画按整数倍最近邻放大，不做插值。自适应前景在 432 px（108 dp）图层上 13 倍放大后居中
（208 px 图框 offset 112，不透明内容 bbox `(125,125)-(307,307)` = 182 px = 45.5 dp，外接圆
64.3 dp < 66 dp 不被裁角）；legacy 方图 48/72/96/144/192 px，圆版取同源方图按半径 = 边长/2
硬裁切，alpha=0 的像素 RGB 一律清零。改桌面图标后同步重出这里的 PNG。

已知限制：hdpi 72 px 不是 16 的整数倍（格宽 4/5 px 交替）；48 px 圆版会把取景框四角裁掉，
minSdk 26 只走自适应图标，该档不显示；没有提供主题化单色（monochrome）图层。

## 局域网发现

「添加面板」对话框打开后监听 UDP 38090 十一秒（覆盖桌面端 10 秒公告周期），列出名称、`ip:端口`、
版本与指纹前 8 位；点选只预填表单，添加前仍要探测并固定证书。公告按 `id` 去重、按 `ts` 取新、
30 秒未刷新即移除；只接受 RFC1918/CGNAT/链路本地源，主机地址取数据包源地址。38090 被占用或
AP 隔离时静默降级为手动输入。细节与测试覆盖见 [`docs/android/DISCOVERY.md`](../docs/android/DISCOVERY.md)。

只读账号可以用「用户名 + 空口令」登录：用户名仍必填，空口令会发给服务端，scope 由服务端返回；
管理操作按服务端权限禁用。

## 设备同步

- 配对：桌面 `POST /api/pair/start` 取码 → 手机 `POST /api/pair/complete` 换 `mozd_` 令牌。
  令牌只存 Keystore 加密的 SharedPreferences，日志与 UI 不出现完整令牌。
- 通道：`POST /api/device/channel` 长轮询（25 s hold），桌面经通道下发 `manifest_sig` /
  `manifest_page` / part 读写与 `tombstones` 删除记忆，手机执行并回报。
- 删除记忆：`TombstoneStore` 把本机删除过的文件记进应用私有目录 `filesDir/bridge-state/`
  （`tombstones.json` + `snapshot.json`），`delete` 删文件前记一条，清单重算时把快照里消失的
  文件补记为墓碑（快照按清单目录分开记；墓碑路径恒为共享根相对，子目录清单的条目带目录前缀）；
  消失条数超过 `max(20, 上轮总数 / 2)` 判为后端临时不可读，本轮不写墓碑也不更新
  快照。切根清空，保留 30 天、上限 20 万条；没有删除记忆时 `tombstones` 回空页而不是 `E_OP`。
- 设备 API（只在 network 入口可用）：`GET|POST /api/device/sync`、`GET /api/device/conflicts`，
  鉴权 `Authorization: Bearer mozd_...`。契约见 [`docs/android/DEVICE_API.md`](../docs/android/DEVICE_API.md)。

## 测试

- 单测：`C:\mz117\gradlew.bat :app:testDebugUnitTest --rerun-tasks`（当前 357 tests / 43 suites）。
- 真机/模拟器验收：独占 `emulator-5554`；装包会互相覆盖，不要 `pm clear` 别人的面板配置。
- 服务端在隔离实例上跑（`MOZU_CONFIG` / `MOZU_STATE_DIR` 指向 `temp/`），HTTPS 走
  `adb reverse tcp:18543 tcp:18543` 后连 `https://127.0.0.1:18543`——`10.0.2.2` 不在
  服务端 `allowed_hosts` 里，会 403「Host 不在允许列表」。

## 文档

- 每个 PR 的设计与验收记录在 [`docs/android/`](../docs/android/)：`FOUNDATION.md`（网络与安全底座）、
  `OVERVIEW.md`、`LINKS.md`、`OPS.md`、`PAIRING.md`、`CHANNEL.md`、`SYNC.md`、`SYNC_UI.md`、
  `DEVICE_API.md`、`DISCOVERY.md`。
- 迁移计划与契约：`docs/PLAN-ANDROID.md`（本地保留，不入库）。
