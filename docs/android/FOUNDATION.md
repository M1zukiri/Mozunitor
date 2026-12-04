# Android 客户端基础壳

`android/` 是 Mozunitor 的 Kotlin 原生客户端，当前版本提供可运行的地基：面板配置、登录会话、CSRF、TOFU 证书固定、设置持久化，以及登录后的节点总览。总览读取 `GET /api/state` 展示节点摘要与分组服务卡片；顶栏「服务入口」进入 `links/{panelId}`（见 `LINKS.md`），每个服务可进入停止/重启、自定义操作与历史页（见 `OPS.md`）。文件同步不在本版本范围内。

## 模块

单 `app` 模块，命名空间 `com.mozunitor.app`，包按职责分两层：

```
core/
  model/      PanelUrl、PanelConfig、SessionState、ApiError、PanelState
  network/    PanelHttpClient、MemoryCookieJar、CsrfInterceptor、ApiErrorMapper
  auth/       Protocol（登录请求/响应）、CredentialStore
  security/   TlsFingerprint、PinnedTrustManager、FingerprintProbeTrustManager、SecureClientFactory
  panel/      PanelRepository（DataStore）、PanelSessionRegistry、PanelProbe
  device/     DeviceBridge、DeviceChannelClient、LocalOpExecutor、ShareBackend 与 File/SAF 实现、ShareRootStore
  ui/theme/   Compose 主题
feature/
  login/      登录页与 LoginViewModel
  panels/     面板列表、添加面板与指纹探测、已登录卡片入口
  overview/   节点总览、状态模型与手动刷新
  settings/   指纹录入、清除内存会话
  navigation/ NavHost 与路由
```

依赖在 `AppContainer` 手动装配，没有 Hilt/Koin。会话状态用 `StateFlow` 暴露，网络与 DataStore 操作跑在 `Dispatchers.IO`。

`PairEntryHost` 的「设备桥」悬浮按钮只在 `panels`、`overview/{panelId}`、`settings`、`sync` 显示，`login/*`、`links/*`、`ops/*` 隐藏，避免遮挡应用内 WebView 与服务操作页底部内容。

## 版本基线

| 组件 | 版本 |
| --- | --- |
| Gradle | 8.13 |
| AGP | 8.10.1 |
| Kotlin | 2.1.21 |
| Compose BOM | 2025.05.01 |
| Navigation Compose | 2.9.0 |
| OkHttp | 4.12.0 |
| minSdk / compileSdk / targetSdk | 26 / 36 / 36 |
| Java / Kotlin target | 17 |

版本统一由 `gradle/libs.versions.toml` 管理。

## 面板地址

`PanelUrl.parse` 只接受 http(s)：

- 不带 scheme 的输入补 `https://`，端口保留。
- 服务端接口按根路径精确匹配，带路径前缀的地址直接拒绝（例如 `https://host/mozu`）。
- 内嵌凭据、查询参数与片段一律拒绝。
- 默认端口不写进 `origin`，IPv6 主机加方括号。
- `apiUrl(path)` 固定在根路径拼接，例如 `/api/state` → `https://host/api/state`。

## 会话与 CSRF

- 登录 `POST /api/session/login`，请求体 `{"username","password"}`：用户名必填，口令可为空——空口令表示只读进入，`scope` 由服务端返回 `read`；成功后保存响应里的 `csrf` 与 `scope`，状态机进入 `LoggedIn`。
- 除 GET/HEAD/OPTIONS 外的请求自动补 `X-Mozunitor-CSRF`；调用方已设置同名头时不覆盖。
- 注销 `POST /api/session/logout` 后无论服务端返回什么都在本地清空 Cookie 与 CSRF。
- 401 清会话回登录；403 按响应体是否包含 `CSRF` 区分令牌失效与权限不足；409 表示重启锁未释放。

服务端 Cookie 不区分端口，因此每个面板持有独立的 `OkHttpClient` 与独立 `MemoryCookieJar`。同一主机的两个面板不会互相携带会话。

会话 Cookie 只存在内存，进程结束即失效。

## 证书固定（TOFU）

首连流程：

1. 用探测客户端连接面板，`FingerprintProbeTrustManager` 读取叶子证书 SHA-256 后立即抛出异常中断握手，不信任任何证书。
2. 把指纹展示给用户；用户可选「与 `GET /api/security` 的 `network.tls_fingerprint` 比对」后再确认。
3. 确认添加时把规范化指纹写入面板配置。

之后的每个请求都走 `PinnedTrustManager`：只接受叶子证书 SHA-256 等于固定指纹且证书在有效期内的链。指纹不一致时握手失败，客户端记录不匹配状态并映射为 `PinMismatch`，UI 提示重新确认指纹。

登录成功后客户端请求 `GET /api/security`，从响应体的 `network.tls_fingerprint` 读取服务端上报的指纹并复核；字段缺失按服务端错误处理，字段存在但为空串（网络入口关闭时服务端 `TLS_FINGERPRINT = ""`，见 `monitor_server.py:5759`）同样按缺失处理，不一致时立即清会话并阻断。只读账号访问该接口得到 403，此时以首连捕获的指纹为准。其它核对失败（超时、5xx）不会静默放行，登录页显示「无法核对服务端证书指纹」。

主机名与证书不一致时允许继续，但面板列表与登录页会标注「主机名不匹配」，且该放行只对已固定指纹的面板生效。

不存在全放行 `TrustManager`，也没有关闭固定的开关；应用层禁用明文流量（`usesCleartextTraffic="false"` 与 `network_security_config`）。

## 错误映射

| 来源 | `ApiError` |
| --- | --- |
| 401 | `Unauthorized` |
| 403 且响应体含 CSRF | `Csrf` |
| 其它 403 | `Forbidden(detail)`，保留服务端原因 |
| 409 | `RestartLocked` |
| 证书指纹不匹配 | `PinMismatch` |
| 超时、连接失败、其它 TLS 失败 | `Network` |
| 其它 HTTP 状态码 | `Server(code, detail)`，响应体截断到 200 字符 |

## 持久化边界

| 数据 | 位置 |
| --- | --- |
| 面板列表、活动面板 | Preferences DataStore（`mozunitor_panels`） |
| 面板地址、用户名、证书指纹 | 同上 |
| 面板口令 | EncryptedSharedPreferences（AES256_SIV / AES256_GCM） |
| 设备配对令牌 | EncryptedSharedPreferences（`mozunitor_device_tokens`），Keystore 不可用时退化为内存 |
| 接收目录 | Preferences DataStore（`mozunitor_share_root`）存 SAF 树 URI 与显示名；持久化 URI 授权由系统保存 |
| 会话 Cookie、CSRF | 仅内存 |

Keystore 不可用时 `CredentialStore` 退化为内存存储，设置页显示「本次运行有效」，重新启动后需要重新输入口令。

## 构建与测试

需要 JDK 17+（推荐 JDK 21）与 Android SDK Platform 36、Build-Tools 36.0.0。`android/local.properties` 写入本机 SDK 路径，该文件不入库：

```
sdk.dir=<Android SDK 路径>
```

```
cd android
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

工程路径含非 ASCII 字符时，AGP 需要 `android.overridePathCheck=true`（已写入 `gradle.properties`）；此外 Gradle 8.13 的测试 worker 在这类路径下会以 `ClassNotFoundException` 加载失败，可先用 `subst X: <工程根>` 映射一个纯 ASCII 盘符，再从 `X:\android` 执行同一命令。

产物在 `app/build/outputs/apk/debug/app-debug.apk`。单元测试覆盖面板地址解析、CSRF 头注入、Cookie 隔离、指纹规范化与固定、错误映射、`PanelState` 状态解析、读请求错误分流与总览刷新，基于 MockWebServer 与自签证书的登录、注销、指纹不匹配阻断，以及服务操作页的状态/权限/表单/历史解析与停止/重启/409/401 分支；设备桥覆盖路径拒绝、按 offset 读写与暂存提交、清单分页与 384 KiB 预算、SAF 路径分段与子树校验。

模拟器与真机验收（冷启动、登录往返、双面板不串会话）不在自动化范围内。
