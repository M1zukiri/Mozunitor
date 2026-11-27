# Android 服务操作与历史

服务入口页每张卡片右侧的「操作」进入 `ops/{panelId}/{serviceId}`：停止、重启服务，执行服务声明的自定义 op，并查看该服务的操作历史。页面只读 `/api/state`、`/api/history` 与 `/api/op`，不写本地缓存。

## 路由

```
panels → login/{panelId} → overview/{panelId} → links/{panelId} → ops/{panelId}/{serviceId}
```

- 服务入口页的「操作」带上 `serviceId` 跳转；返回键回到服务入口页。
- 页面收到 401 时清空该面板的内存会话，短暂显示原因后跳回 `login/{panelId}`，并把操作页从回退栈移除。
- 服务列表仍只由 `kind == "link"` 的 op 与 `access` 决定；没有入口的服务也保留卡片，操作页入口不依赖 link op。

## 数据来源

`feature/ops/OpsModels.kt` 自带反序列化模型，不复用 `core/model/PanelState.kt`：操作页需要 `stop_warn`、`restart_why` 与完整的 `ops[].fields`，这些字段不在 `PanelState` 中。

| 服务端字段 | 用法 |
| --- | --- |
| `groups[].items[]` | 按 `id` 找到目标任务服务；服务名取 `name`，为空回退 `id` |
| `items[].status` | 服务状态文案 |
| `items[].stoppable` | 是否显示可用的「停止」 |
| `items[].stop_warn` | 停止确认弹窗中的风险提示 |
| `items[].restart_kind` | 为空或 `none` 时禁用「重启」 |
| `items[].restart_why` | 重启不可用时的原因 |
| `items[].ops[]` | 自定义操作；`id`、`name`、`kind`、`level`、`fields`、`url`、`endpoint`、`body` |

- 服务端在 `/api/state` 中原样下发 `ops` 定义（定义本身不是秘密）；真正的权限在路由 scope 与 op 级 `_authorized(level)`。客户端按登录 scope 过滤，只为不渲染当前会话不可用的操作：`read` 看不到 `write`/`admin` 操作，`write` 看不到 `admin` 操作。
- `kind == "link"` 的 op 不在操作页显示，它属于服务入口页。
- 缺少 `id` 或 `kind` 无法识别的 op 直接跳过。
- `level` 缺省时按服务端规则推导：`action`、`run` 为 `write`，其余为 `read`。
- `fields[].from` 是服务端从其他来源取值的字段，客户端跳过，不渲染输入框。

## 停止与重启

- 请求分别是 `POST /api/stop` 与 `POST /api/restart`，body 为 `{"id":"<serviceId>"}`；两者都先弹确认框，取消不发请求，确认只发一次。
- 停止按钮可用的条件：会话至少为 `write`、`stoppable == true`。重启按钮可用的条件：会话至少为 `write`、`restart_kind` 非空且不是 `none`。
- 禁用时按钮下方显示原因：`restart_why`，或「该服务未声明停止方式」「该服务未声明重启方式」。
- 存在 `stop_warn` 时，确认弹窗用错误色显示提示。
- 只读会话两个按钮都禁用，并显示「当前会话是只读权限」。
- 请求进行中按钮禁用并显示进度；同一时间只允许一个操作。
- 409 优先显示服务端返回的 `error` 原文（重启/终止与通用操作两套文案），本地「服务正忙」只作兜底；页面进入锁定状态，写操作禁用，直到用户刷新或重新进入页面。
- 不提供独立的「启动」按钮：服务端没有 `/api/start`，`/api/restart` 同时完成终止与启动，把「启动」映射到重启会误导用户。

## 自定义操作

操作列表来自 `/api/state` 的 `ops[]`，按 `kind` 分派：

| kind | 交互 | 请求 |
| --- | --- | --- |
| `view` | 点「查看」 | `GET /api/op?id=<sid>&op=<opId>`，渲染 `sections` |
| `panel` | 点「查看」 | `GET /api/op?id=<sid>&op=<opId>`，渲染 `sections` |
| `action` | 点「填写」，按 `fields` 出表单 | `POST /api/op?id=<sid>&op=<opId>` |
| `script` | 点「填写」，按 `fields` 出表单 | `POST /api/op?id=<sid>&op=<opId>` |
| `run` | 点「填写」，按 `fields` 出表单 | `POST /api/op?id=<sid>&op=<opId>` |
| `link` | 不显示 | 不适用 |

表单规则：

- 字段类型按 `type` 映射：`int`、`float`、`bool`、`choice`、`string`、`text`；`choice` 的选项取 `choices`（兼容 `options`）。
- 默认值取 `default`；布尔缺省为 `false`，选项的默认值不在候选中时留空，不自动选中第一项。
- 服务端契约没有「必填」概念：非布尔字段为空时不拦截，也不提交该字段，由服务端决定是否接受；只有填了值才校验格式：整数/小数可解析且满足 `min`/`max`/`step`，`choice` 必须落在 `choices` 内。布尔字段始终提交，值取开关状态。
- 只提交服务端声明过的非空字段；空白文本不提交。
- `run` 类操作如果声明了固定 `body`，客户端按服务端 `{**payload, **op.body}` 的顺序合并，固定字段覆盖同名表单值；提交时服务端仍会再合并一次，`id` 始终以 URL 为准。
- 提交成功或失败后都渲染 POST 响应中的 `sections` 与 `steps`；`ok == false` 显示失败标题，但保留步骤与 section 内容。
- `action`、`script` 的 `write` 操作与停止/重启共用服务端重启锁；冲突时同样进入 409 状态。

## 历史

- 每次进入或刷新页面请求 `GET /api/history?id=<sid>`，默认 20 条；不做本地缓存，退出重进重新拉取。
- 响应为 `{id, sections}`，按 `kind` 渲染四种 section：`kv`、`table`、`notes`、`text`。不假设列名或列数，列头和单元格全部来自响应。
- `table` 的单元格可以是字符串，也可以是 `{t, hot, dim}`；`hot` 用错误色强调，`dim` 用次要色。单元格里的 `btn` 只显示文案，不发起操作。
- 没有记录时服务端返回 `notes`「还没有记录到任何动作」，原样显示。
- 停止、重启或自定义操作成功后重新拉取 `/api/state` 与 `/api/history`，页面显示新的状态与审计行。
- 历史加载失败只影响历史卡片，服务与操作按钮保持可用。

## 错误与会话

- 所有 POST 由 `PanelHttpClient` 的 `CsrfInterceptor` 自动补 `X-Mozunitor-CSRF`；调用方不接触令牌。403 响应体含 CSRF 时提示「CSRF 令牌失效，请重新登录」，其余 403 提示「权限不足」或服务端给出的原因。
- 409 优先显示服务端返回的 `error` 原文，缺省时用本地「服务正忙」兜底；进入锁定状态并禁用写操作，直到刷新。
- 401 清空该面板会话并跳回登录页；不把 Cookie、CSRF 令牌或服务端口令写进日志。
- 首次加载失败显示整页错误态；已有内容时刷新失败保留旧内容，只在顶部显示错误与重试。
- 面板配置尚未读出、面板被删除、服务不在 `/api/state` 中，分别显示对应的缺失态。

## 渲染

- 页面从上到下：服务名与状态、停止/重启、权限与不可用原因、操作历史、自定义操作。
- 操作历史按 section 顺序渲染；表格首列比其他列宽，`mono` 文本用等宽字体，`notes` 的 `warn`/`error` 用错误色。
- 自定义操作每行显示名称、权限级别、`run` 的 endpoint，以及「查看」或「填写」按钮。
- 表单、确认、只读视图、执行结果都用对话框呈现，关闭后回到服务页，不丢历史。

## 测试

从 Android 工程目录执行：

```
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

单元测试（`app/src/test/java/com/mozunitor/app/feature/ops/`）：

- `OpsModelsTest`：服务与 op 解析、未知 kind 与缺 id 跳过、scope 过滤、`stoppable`/`restart_kind` 缺失时的按钮可用性与原因、只读会话、表单默认值、空字段不拦截、数字/范围/步长/choice 校验、只提交声明字段、`run` 固定字段覆盖、停止 body 与 URL 编码。
- `OpsSectionsTest`：`kv`/`table`/`notes`/`text` 四种 section、未知 kind 跳过、`rows` 为数组、空历史、缺 `sections`、非法 JSON、停止结果的 `ok`/耗时/释放内存/提权/步骤、字符串步骤、`started` 与 `ok=false`。
- `OpsViewModelTest`：状态与历史加载顺序、停止/重启的确认与只发一次、不可用服务不发请求、409 锁与重复提交拦截、403 不跳登录、401 标记会话失效、action 表单校验与提交、空字段提交、刷新期间操作完成后补拉状态、`run` 合并、`view` 的 GET sections、历史 401 与格式错误、刷新失败保留旧内容、服务缺失、只读会话拒绝写操作、状态 JSON 错误、失败后恢复可操作。

## 已知缺口

- 模拟器验收已对 D3 执行：停止、重启、自定义 action、历史持久化与日志检查通过；409 未在 live 撞到锁窗口，由单元测试覆盖。步骤与证据在 `temp/pr104/`，不随仓库提交。
- D3 有 `link` 与 `action`（`set-label`，`json_file`）两类 op；`script`/`run` 的表单与提交路径由单元测试覆盖。
- 历史表格中的 `btn` 单元格只读展示，不支持在 Android 端触发；该交互在桌面面板完成。
- 不做文件同步与本地历史缓存。
- 实测 stop 6.8 s、restart 1.5 s、action 0 s；stop 超过 2 s 目标，耗时在服务端终止进程阶段。点击到进度 < 100 ms 未测量。
