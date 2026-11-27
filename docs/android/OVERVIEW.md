# Android 总览页

登录成功后进入总览页：读取 `GET /api/state`，按服务端返回的顺序展示节点摘要与分组服务卡片。页面只读；顶栏「服务入口」进入 `links/{panelId}`（见 `LINKS.md`）。重启/停止操作与设备通道不在本页范围。

## 路由

```
panels → login/{panelId} → overview/{panelId}
```

- 登录成功以 `overview/{panelId}` 为目标，并把登录页从回退栈移除；返回键回到面板列表。
- 已登录面板的卡片提供「打开总览」，直接进入 `overview/{panelId}`，不再要求重新登录。
- 总览页收到 401 时清空该面板的内存会话，短暂显示原因后跳回 `login/{panelId}`，同样从回退栈移除总览页。

## 数据来源

`core/model/PanelState.kt` 只声明总览用到的字段，未声明的顶层字段（`peers`、`mesh`、`restarts` 等）由 `ignoreUnknownKeys` 忽略。

| 服务端字段 | 模型 |
| --- | --- |
| `node.id` / `node.name` | `StateNode` |
| `summary.up` / `down` / `total` / `deps_broken` | `StateSummary` |
| `groups[].id` / `title` / `items` | `ServiceGroup` |
| `items[].status` | `ServiceItem.status`，经 `ServiceHealth.of` 归为 `UP` / `DOWN` / `UNKNOWN` |
| `latency_ms` / `detail` / `since` | `latencyMs` / `detail` / `since`（epoch 秒） |
| `restart_kind` / `stoppable` / `ops` / `interface` / `needs` / `deps_broken` | 同名字段；`ops` 只保形为 `JsonObject`，本页不渲染 |

`status` 缺失、为空或无法识别（例如 `degraded`）一律按 `UNKNOWN` 显示，不视为正常。

## 渲染

- 顶部为节点名与摘要：`在线/总数`，有异常时追加 `· N 异常`，有依赖缺失时追加 `· N 依赖未就绪`。
- 分组标题按 `groups[]` 顺序渲染；`items` 为空的分组不占位。分组内服务按服务端顺序渲染。
- 卡片左缘状态色：`UP` 用主题主色，`DOWN` 用错误色，`UNKNOWN` 用次要文字色。状态文字对应「正常 / 异常 / 未知」。
- 有 `latency_ms` 时显示毫秒整数；`detail` 最多三行；`deps_broken` 非空时显示为「依赖未就绪：…」；`since` 显示为本地时区的 `MM-dd HH:mm:ss`。卡片上的「自 <时间>」来自服务端 `since` 字段，`UP` 与 `DOWN` 共用这一字段：前者是服务持续可用的起点，后者是最近一次不可用的起点。
- 首次加载显示整页进度；面板配置尚未从 DataStore 读出时显示「正在读取面板…」，不显示「面板不存在」。已有内容时手动刷新只在标题栏显示进度，旧内容保留。
- 空列表显示「没有可显示的服务」，并给出手动刷新入口。

## 错误处理

`PanelHttpClient.getJson` 把非 2xx 响应映射为 `ApiError`，以 `PanelHttpClient.HttpFailure` 返回，总览页据此分流：

| 情况 | 页面行为 |
| --- | --- |
| 401 | 清会话，跳回登录页 |
| 403 | 保留页面，横幅显示 `ApiErrorMapper` 给出的原因（如「权限不足：只读账号」） |
| 409 | 横幅显示重启锁提示 |
| 证书指纹不匹配、网络失败、5xx | 横幅显示对应说明；已有内容不丢 |
| 响应体无法解析 | 横幅显示「面板状态格式无法解析」 |

已有内容时的错误用顶部横幅加重试按钮呈现；首次加载即失败时用整页错误态。

## 构建与测试

从 Android 工程目录执行：

```
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

单元测试覆盖：

- `PanelStateTest`：完整状态解析、顶层/服务项缺字段、未知与大小写混杂的 `status`、未知字段忽略。
- `OverviewViewModelTest`：分组顺序与空分组过滤、空列表态、401/403/409 分支、刷新失败保留旧内容、刷新成功清除错误、非法响应体。
- `PanelHttpClientReadTest`：读入口携带会话 Cookie 与 `Accept`、401 清会话、403 保留服务端原因、409 归类为重启锁。
- `PanelLookupTest`：面板配置未读出时为加载态、列表内缺失时为不存在、命中时返回面板。
- `PanelActionsTest`：已登录卡片同时给出「打开总览」与「登出」，未登录时只给出登录。

真机/模拟器验收需要可访问的 HTTPS 面板实例与已固定的指纹；会话 Cookie 只在内存，重装应用后需重新登录。
