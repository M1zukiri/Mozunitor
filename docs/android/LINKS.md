# Android 服务入口

总览页右上角的「服务入口」进入服务列表：从 `GET /api/state` 的 `ops` 读取 `kind == "link"` 的入口，按分组与服务展示。面板同主机的 HTTPS 页面在应用内 WebView 打开；证书指纹只对面板本身（scheme、host、端口全等）的请求放行。其余地址默认拦截，可在每个面板上单独放开到系统浏览器。每张服务卡片的「操作」进入该服务的操作与历史页。

## 路由

```
panels → login/{panelId} → overview/{panelId} → links/{panelId}
```

- 总览页标题栏的「服务入口」跳转 `links/{panelId}`，返回键回到总览页。
- 服务入口页收到 401 时清空该面板的内存会话，短暂显示原因后跳回 `login/{panelId}`，并把服务入口页从回退栈移除。
- 面板列表页尚未提供服务入口（本单元写集不含 `feature/panels/**`，留 104/108 单元）。

## 数据来源

`feature/links/LinksState.kt` 自带只读反序列化模型，不复用 `core/model/PanelState.kt`：`PanelState` 没有 `fwd_port` 与 `access` 字段，且本单元不改 `core/model/**`。

| 服务端字段 | 用法 |
| --- | --- |
| `groups[].id` / `title` / `items` | 分组标题取 `title`，为空回退 `id`；空分组不显示 |
| `items[].id` / `name` | 服务名取 `name`，为空回退 `id` |
| `items[].fwd_port` | 回环地址改写为面板主机时使用的转发端口 |
| `items[].ops[]` | 只取 `kind == "link"` 的项；文案取 `label`，为空回退 `name`，再为空用「打开」；地址取 `url` |
| `items[].access` | 服务没有 link op 时，`kind == "url"` 的 `url` 作为唯一入口，文案取 `label` |

服务端其余字段忽略。

## 地址改写

`feature/links/LinkUrl.kt` 在展示与打开前改写入口地址：

- 主机是回环地址（`127.0.0.1`、`localhost`、`::1`，忽略大小写与 IPv6 方括号）且 `fwd_port` 在 1–65535：改为面板的 scheme、面板的 host、转发端口；路径、查询串、片段保留。
- 没有 `fwd_port`、主机不是回环、端口非法或地址无法解析：保持原样。
- 与桌面面板的「局域网」按钮语义一致：scheme 取自面板（对应网页端 `location.protocol`），端口取转发端口，而不是沿用入口 URL 的 scheme。
- IPv6 面板主机输出时加方括号。

## 打开策略

`feature/links/LinkPolicy.kt` 决定每个入口的打开方式：

| 条件 | 行为 |
| --- | --- |
| scheme 不是 http/https、内嵌用户名或口令、空地址 | 不进入列表；策略层遇到时拦截并说明原因 |
| HTTPS、面板也是 HTTPS、host 与面板一致 | 应用内 WebView，不受开关影响 |
| 其余地址（HTTP、异主机 HTTPS、面板本身是 HTTP） | 开关关：拦截并提示；开关开：交给系统浏览器 |
| 页面内主框架跳转到非 HTTPS 或非面板 host 的地址 | WebView 内拦截并提示 |

- 「允许外部打开」按面板独立保存，默认关闭；存放于 SharedPreferences `mozunitor_links`，键为 `allow_external:<panelId>`。
- 开关下方的说明写明风险：地址会进入浏览器历史与网络。
- 外部打开使用 `Intent.ACTION_VIEW`，不引入 Custom Tabs 依赖；没有可用浏览器时提示「没有可用的浏览器」。

三处来源判定刻意不同：主框架导航按「HTTPS + 同 host」放行，让 `fwd_port` 转发的页面继续跳转；SSL 错误放行按「scheme/host/端口全等」，只信任面板本身；Basic Auth 回填按「认证 host 与页面地址都落在面板来源」，避免把凭据交给转发端口上的服务。

## 应用内 WebView

`feature/links/LinkWebView.kt`：

- JavaScript 与 DOM Storage 开启；文件访问与 content 访问关闭；`mixedContentMode = NEVER_ALLOW`。
- `onReceivedSslError` 先确认出错地址的 scheme、host、端口与面板全等（`PanelOrigin.urlMatches`），再取面板的 `certSha256` 与服务器叶证书的 SHA-256 指纹比对（先归一化 `sha256:` 前缀、冒号、空白与大小写），最后校验证书有效期；通过才 `proceed()`，不通过 `cancel()` 并显示错误页。不因系统证书链错误而放行；`sslError == null` 时直接 `proceed()`。
- HTTP Basic Auth 只对面板本身回填：回调的 host 与回调时的页面地址（scheme/host/端口）都匹配面板时才使用面板用户名与登录时保存的口令。WebView 的认证回调不提供被质询资源自己的端口，端口以页面地址为准；同主机不同端口（例如 `fwd_port` 转发端口）的页面一律 `cancel()`，避免把面板凭据交给转发端口上的第三方服务；未保存口令时取消并提示回登录页勾选「记住口令」。
- WebView 是独立的未登录会话：不注入 OkHttp 的 Cookie/CSRF 会话，需要登录的页面在 WebView 内自行登录。退出 WebView 时尽力清理：`removeAllCookies` 的回调里 `flush()`，并清空 `WebStorage`；系统可能保留到下次启动前，不保证下一次打开绝对不继承会话。
- 主框架加载失败显示错误页，带「重试」与「关闭」。
- 主框架导航放行 HTTPS + 面板 host（不看端口），与打开策略一致；SSL 放行与 Basic Auth 仍要求面板来源全等。
- 返回键先回退 WebView 历史，到根后关闭页面。
- logcat 标签 `MozuLinks` 记录 `first-paint ms=`、`first-screen ms=`、`ssl-ok`、`ssl-cancel reason=`、`basic-auth host=`、`blocked-navigation`；只记 host 与 path，不记查询串、口令或指纹。

## 渲染

- 列表按 `groups[]` 顺序渲染；空分组不占位，没有入口的服务仍显示并标注「无外部入口」，「操作」入口不受 link op 限制。
- 服务卡显示服务名，以及每个入口的文案、实际地址（等宽小字、单行省略）和徽标：`应用内` / `浏览器` / `已拦截`。徽标随「允许外部打开」即时更新。
- 首次加载显示整页进度；已有内容时刷新只在标题栏显示进度，旧内容保留。
- 面板配置尚未从 DataStore 读出时显示「正在读取面板…」；面板被删除显示「面板不存在或已被删除」。
- 无入口时显示「面板没有声明可打开的服务」、声明方式说明与刷新按钮。
- 已有内容时刷新失败显示顶部横幅与重试；首次加载失败显示整页错误态。

## 测试

从 Android 工程目录执行：

```
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

单元测试（`app/src/test/java/com/mozunitor/app/feature/links/`）：

- `LinkRewriteTest`：回环地址改写为面板主机 + 转发端口、已有主机不改、IPv6 回环、无 `fwd_port` 原样、空路径补 `/`、路径/查询/片段保留、非法端口、IPv6 面板加方括号。
- `LinkPolicyTest`：HTTP 默认拦截、开关放开后走外部、异主机 HTTPS、同主机 HTTPS 恒定走 WebView、面板本身是 HTTP、javascript、内嵌凭据。
- `SslPinTest`：指纹匹配、带 `SHA256:` 与冒号的归一化匹配、指纹不一致、空证书、非法指纹、换证书；`decide` 覆盖无 SSL 错误直接放行、错误地址端口不同取消、地址缺失取消。
- `PanelOriginTest`：认证 host 与页面地址同时匹配才回填、同主机转发端口不回填、host 不带端口、异主机、IPv6 方括号、`@`/多余冒号/非法端口拒绝、导航只要求 HTTPS + 同 host、页面地址 scheme/host/端口全等、空值与非法值。
- `UrlSchemeTest`：放行 http/https；拒绝 javascript、file、intent、data、ftp、ws 与内嵌凭据。
- `LinkEntriesTest`：link op 解析与改写、`access` 回退、非法 scheme 过滤、重复地址去重、无入口服务仍占位、空分组与文案回退。

模拟器验收使用 D3 隔离实例：

- `demo1`（HTTPS 同主机）在应用内 WebView 渲染面板页，logcat 出现 `ssl-ok`。
- `demo-web`（HTTP）默认拦截并显示原因；开启「允许外部打开」后由系统浏览器打开页面。
- 把面板指纹换成另一张自签证书的指纹后，打开 `demo1` 显示错误页「页面加载失败 / 证书指纹与面板固定值不一致」，logcat 出现 `ssl-cancel reason=证书指纹与面板固定值不一致`。

性能实测（打开本机 `demo1`）：WebView 引擎就绪后 first-paint 540–1172 ms，first-screen（`onPageFinished`）1365–2154 ms；其中强制停止应用后重新登录的进程为 628 / 1651 ms。模拟器启动后首次创建 WebView 时包含引擎初始化，first-paint 3346 ms、first-screen 5616 ms；该一次性开销不属于服务页面本身。

## 已知缺口

- 面板列表页入口：本单元写集不含 `feature/panels/**`，留 104/108 单元。
- HTTP Basic Auth 分支未在模拟器覆盖：D3 面板根页是自家登录表单，不发起 Basic Auth challenge；凭据回填的端口收紧由 `PanelOriginTest` 覆盖，缺口令取消只有代码路径，未做 live 验证。
