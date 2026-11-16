# SPEC: Mozunitor 1.2 —— 节点发现、账号互联与统一服务入口

> 这份 SPEC 是 1.2.0 执行的唯一参照。它必须自洽：点名文件与接口、写明不做什么、以可运行的
> 验收检查收尾。用户确认本文件之前，不开始改代码。
>
> 版本：1.2.0（B 位；用户已确认「1.2.0 增量叠加」，不删 1.1 的配对码、设备配对、SSH 中继与
> ticket 转发）。上一版：1.1.6。

## 1. 目标（要做什么 / 为什么）

在现有 1.1 的安全管线上增量加入两件事：

1. **同网段/Tailnet 内的节点发现与账号互联**：节点用 LAN UDP 广播 + Tailnet 枚举互相发现，
   用「用户名 / 口令」挑战应答认证；同用户名可读取，同口令可控制；认证通过后，节点上的
   注册服务可通过认证隧道在对方本机端口上使用。
2. **服务接入契约**：把 `services.json` 的隐式约定升级为显式 `interface` 声明——生命周期
   四类（状态/启动/重启/停止）必填（不能执行时显式 `unsupported` + 原因），高级面板与
   可写参数由服务声明、后端通用执行、前端通用渲染；提供 Agent 可读的接口与帮助文件，
   使接入与修改配置不需要再加中间层、也不需要改面板 Python 代码。

解决的问题：当前发现环路失效、节点互联依赖人工配对码与手写地址、服务通路靠手工 forwards +
SSH 中继拼装、服务生命周期选填且缺失静默。

## 2. 范围

### 要做（In scope）

- **账号**：每节点首启创建 `用户名 + 口令` 账号；本地登录支持「用户名 = 只读」「用户名 + 口令 = 控制」；
  口令仍走 scrypt，新增 read/control 派生密钥；旧 1.1 登录路径保留（增量）。
- **发现**：LAN UDP 广播 + `tailscale status` 枚举（仅 `100.64.0.0/10`）；广播不含凭据；
  只接受 RFC1918 / CGNAT 来源；手动添加地址作为防火墙兜底。
- **互联认证**：`/api/mesh/*` 挑战应答（HMAC-SHA256），读证明用用户名派生密钥、控制证明用
  口令派生密钥；签发短 TTL 的 `mozm_` 会话；首次成功认证后钉对端证书指纹（TOFU），指纹变化拒绝。
- **节点面板**：已发现/已连接节点列表、来源（LAN/Tailnet）、权限级别、延迟、指纹状态；
  忘记节点；手动地址。
- **服务契约**：`services[].interface`（version 1）声明 lifecycle 四类 + `mesh` 暴露 +
  `advanced`（panels/settings/actions）；加载与写配置时校验；违规项在面板列出精确错误；
  旧字段（`probe/restart/stop/ops/settings`）继续可用并规范化到 interface。
- **高级面板通用化**：适配器从 5 个硬编码扩展为声明式 `json_file` / `http_json` / `script`
  三类 + 复用既有 builtin；面板 sections 复用现有 `kv/table/notes/text` 渲染器；写操作走
  既有 CSRF/审计/确认流程。
- **隧道与端口**：控制口令认证后，B 在 `127.0.0.1` 为 A 声明 `mesh.expose` 的服务建本地端口；
  默认端口 = 服务声明端口，冲突顺延，面板可覆盖，留空回默认；端口映射持久化。
- **服务端零改动**：A 侧服务保持原有监听（通常回环）；不装中间件、不加 sidecar、不改服务代码。
- **帮助文件**：`docs/SERVICE-INTERFACE.md`、`docs/MESH-TUNNEL.md`、`docs/examples/*`；
  JSON Schema 与 `tools/validate_services.py` 供 Agent 读取与校验。

### 不做（Out of scope）

- 不删 1.1 的配对码（`mozd_`/`mozn_`）、设备配对、SSH 中继、ticket 转发。
- 不做公网暴露、不引入中心中继服务器、不做 UPnP / NAT 穿透、不跨 internet。
- 不做 `/s/<服务>/` 子路径反代（本轮只做隧道 + 本机端口）。
- 不引入 mDNS/zeroconf 或任何第三方依赖；仍只用标准库 + `cryptography`。
- 不做多账号/角色系统（每节点单账号；扩展点留在文档里）。
- 不做服务自动注册（注册仍写 `services.json`，Agent 按帮助文件修改）。
- 不改主题系统、不改现有探针/保活/重启的语义。

## 3. 涉及的文件与接口

| 文件 / 模块 | 改动 | 说明 |
| --- | --- | --- |
| `mozunitor/security/account.py` | 新增 | 账号记录、read/control 密钥派生、scrypt 登录校验、轮换 |
| `mozunitor/security/mesh.py` | 新增 | 挑战 nonce、证明校验、`mozm_` 会话、节点记录与指纹钉住 |
| `mozunitor/mesh/discovery.py` | 新增 | UDP 广播收发、报文校验、Tailnet 枚举、候选表与 TTL |
| `mozunitor/net/listeners.py` | 修改 | 暴露 listener 地址/端口供发现公告使用（不改绑定规则） |
| `monitor_server.py` | 修改 | 新路由 handler、隧道代理、`/api/state` 的 `mesh` 段、配置加载校验、跨节点动作走 mesh 会话 |
| `mozunitor/security/authz.py` | 修改 | 新增 mesh/account 路由；公开流程登记；写接口 csrf/content_type 声明 |
| `mozunitor/security/state.py` | 修改 | 账号接入认证、mesh token 认证分支、会话 scope 扩展 |
| `static/index.html`、`static/js/api.js`、`static/js/app.js` | 修改 | 登录表单加用户名字段；只读/控制会话；401 门禁不变 |
| `static/js/mesh.js`（新增）、`static/js/settings.js`、`static/js/side.js`、`static/js/ops.js` | 修改/新增 | 节点与端口面板、账号设置、服务接口诊断、高级面板通用渲染 |
| `services.example.json` | 修改 | 增加 `mesh` 与 `interface` 示例（含 Ollama / 网页 / 脚本密码） |
| `docs/SERVICE-INTERFACE.md`、`docs/MESH-TUNNEL.md`、`docs/examples/*` | 新增 | 面向 Agent 的接入契约与场景示例 |
| `tools/schema/service-interface.schema.json` | 新增 | 机器可读 JSON Schema |
| `tools/validate_services.py` | 新增 | 离线校验配置并输出可操作的错误清单 |
| `tools/security_selftest.py`、`tools/security_http_selftest.py` | 修改 | 新增账号/发现/认证/隧道/契约用例，原有用例不得减少 |
| `tools/mesh_selftest.py`、`tools/service_interface_selftest.py`、`tools/ui_mesh_check.py` | 新增 | 双实例互联、契约校验、Playwright 前端验收 |
| `AGENTS.md`、`README.md`、`docs/SPEC.md`、`NOTES.md` | 修改 | 交付后同步事实与进度 |

约束：不新增第三方依赖；Python ≥ 3.11；Windows 桌面与 onefile exe 两条路径都要能跑；
所有写操作走既有 CSRF/审计/确认；不得把账号密钥、`mozm_` token 写进日志或 `services.json`。

参考的现有模式：`mozunitor/security/nodes.py` 的「Bearer + 证书指纹钉住」HTTP 客户端、
`monitor_server.py` 的 `_pump`/`_proxy_conn` 字节对拷与 `authz.ROUTES` 声明式路由。

## 4. 方案要点与取舍

### 4.1 账号与两级权限

- `.state/account.json`：`read_key = PBKDF2-SHA256(username, salt="mozu-mesh-read-v1", 200k)`、
  `control_key = PBKDF2-SHA256(password, salt="mozu-mesh-control-v1", 200k)`、
  登录记录 `scrypt(password, random salt)`（复用 `passwords.py`）。
- 本地登录：`POST /api/session/login {username, password}`。用户名 + 口令 → `write` 会话；
  只有用户名（口令留空）→ `read` 会话；只有口令（1.1 旧客户端）→ 旧路径 `write` 会话。
- 首启 `POST /api/setup/complete {username, password}` 创建账号；用户名 ≥ 8 字符（当作只读密钥，
  文档明确「用户名不是公开标识」），口令 ≥ 8。
- 1.1 升级：旧 `.state/security.json` 不动；设置页「账号」创建账号后 mesh 功能才启用；
  未创建账号时面板提示原因，不静默失败。
- 取舍：不把用户名当公开账号（否则「同用户名只读」可被冒充）；不引入多账号。

### 4.2 发现

- UDP 38090（`mesh.discovery.port` 可改），每 10 s 向 `255.255.255.255` 与本机各网卡子网广播
  各发一次；接收端绑定 `0.0.0.0:38090`，报文 ≤ 2 KiB、JSON、`proto:1`。
- 报文：`{moz:1, proto:1, id, name, version, port, tls_fp, ts}`。不含用户名、口令或任何凭据。
- 校验：来源必须 RFC1918/CGNAT；`ts` 偏差 ≤ 120 s；每来源限速 1 条/2 s；TTL 90 s
  （高于 Tailnet 60 s 枚举周期，避免候选周期性消失）；最多记 64 个候选。Tailnet 侧每 60 s 用
  `tailscale status --json` 枚举在线 `100.x`，逐个 `GET /api/mesh/announce` 探测（TLS 指纹从握手取）。
- 候选不自动视为「已连接」：认证成功才进入节点列表；失败保留「已发现、未授权」。
- 取舍：不做 mDNS（避免依赖与实现面）；广播不出 L2，天然满足「同一局域网」。

### 4.3 互联认证与节点记录

1. B `POST /api/mesh/challenge {node_id, node_name}` → A 返回 `{nonce, expires_at(30s), node, tls_fp}`。
2. B 计算 `read_proof = HMAC(read_key_B, "read|1|nonce|B_id|B_fp|A_id")`；
   需要控制时再算 `control_proof = HMAC(control_key_B, "control|1|nonce|...")`。
3. B `POST /api/mesh/authenticate`（body：B 的 id/name/url/fp + 两个 proof）。
4. A 用**自己的** read_key / control_key 复算：read 通过 = B 与自己同用户名；control 通过 = 同口令。
   通过后签发 `mozm_`（32 B，内存态，600 s，scope=read 或 write），并写 `.state/mesh/peers.json`。
   A 同时回 `server_proof = HMAC(read_key, "server|1|nonce|...")`，B 验证后确认对端同组。
5. TLS：客户端 `CERT_NONE` 握手后取 SHA256 与发现值/记录值比对；首次成功认证写入
   `.state/mesh/peers.json`（TOFU）；之后指纹不一致直接拒绝并在面板显示「证书已变化」。
- 限流：`/api/mesh/challenge` 与 `/api/mesh/authenticate` 按来源 IP 5 次失败/300 s、锁 300 s；
  nonce 一次性、30 s 过期、最多 128 个在途；请求体 ≤ 4 KiB。
- 审计：`mesh_auth_ok`、`mesh_auth_failed`（不含密钥）、`mesh_peer_forgotten`、
  `mesh_tunnel_open`、`mesh_tunnel_close`。

### 4.4 隧道与本地端口

- A 侧：`GET /api/mesh/services`（scope read）返回已认证节点可用的服务目录
  （id/name/port/protocol/status 摘要，仅 `mesh.expose=true`）。
- B 侧：为每个已连接节点 × 每个 exposed 服务建 `127.0.0.1:<local>` 监听。
  默认 `<local>` = `mesh.port`（缺省 = target 端口）；占用则 +1 顺延（最多 100 次），
  结果写 `.state/mesh/ports.json`；面板可覆盖（`POST /api/mesh/ports {peer,service,port}`，admin+local）。
- 每个客户端连接：B 与 A 建 TLS 连接 → `POST /api/mesh/tunnel`（Bearer `mozm_`，body `{service}`）
  → A 校验 scope=write、服务已声明且 target 来自配置（绝不从请求取目标）、并发上限（64/节点）→
  回 `HTTP/1.1 200 Connection Established` → 双方对拷字节（复用 `_pump`，半关闭不整关）。
- 目标连接超时 5 s，失败回 502 语义（B 侧直接断开并在面板记 `last_error`）。
- 端口只绑 `127.0.0.1`；不碰网络入口；不新增防火墙规则。
- 取舍：不做多路复用（每连接一条 TLS，简单、支持 WS/任意 TCP）；不做子路径反代。

### 4.5 服务接入契约（`interface`）

每个服务可写 `interface` 块；声明后必须四类齐全：

```jsonc
"interface": {
  "version": 1,
  "lifecycle": {
    "status":  {"probe": {"kind": "http", "url": "http://127.0.0.1:11434/api/tags", "ok": [200]}},
    "start":   {"kind": "exe", "exe": "C:/.../ollama.exe", "args": ["serve"]},
    "restart": {"kind": "exe", "exe": "C:/.../ollama.exe", "args": ["serve"]},
    "stop":    {"kind": "kill_port", "port": 11434}
  },
  "mesh": {"expose": true, "target": "127.0.0.1:11434", "port": 11434, "protocol": "tcp"},
  "advanced": {
    "panels": [
      {"id": "models", "title": "已加载模型", "kind": "http",
       "url": "http://127.0.0.1:11434/api/ps", "method": "GET", "map": "models"}
    ],
    "settings": [
      {"id": "keep_alive", "label": "常驻时长", "type": "choice",
       "choices": ["5m", "30m", "-1"],
       "adapter": {"kind": "http_json", "get": "http://127.0.0.1:11434/api/ps",
                    "set": "http://127.0.0.1:11434/api/generate"}}
    ],
    "actions": [
      {"id": "load", "title": "加载模型", "level": "write",
       "fields": [{"name": "model", "type": "choice", "from": "models"}],
       "adapter": {"kind": "http_json", "method": "POST",
                    "url": "http://127.0.0.1:11434/api/generate"}}
    ]
  }
}
```

- `unsupported`：任何一类不能执行时写 `{"unsupported": "原因（非空）"}`；面板显示为禁用 + 原因，
  不允许静默缺失。校验失败的服务仍加载，但标记 `interface_invalid`，动作禁用并在面板列出错误。
- 兼容：无 `interface` 的旧服务按现有 `probe/restart/stop/ops/settings` 规范化，面板标「未声明接口」；
  更新配置或新增服务必须带 `interface`。
- 适配器：`json_file`（路径 + key 映射）、`http_json`（GET 读 / POST 写，body 模板）、
  `script`（`tools/ops/<svc>/` 白名单脚本，字段经 `MOZU_FIELD_*` 下发）；builtin 五个适配器保留为别名。
- 校验：加载时与 `POST /api/settings` 写回时都跑同一份校验；错误含 JSON 路径，
  供 Agent 直接定位。`tools/validate_services.py` 离线复用同一校验函数。

### 4.6 高级面板与前端

- 面板 = 服务声明的 `panels`（只读数据） + `settings` 表单 + `actions` 按钮；渲染复用现有
  `renderSections` / `opForm` / 侧栏参数表，新增「接口诊断」块。
- 写操作：`/api/service-settings` 与 `/api/op` 不变，仍走 write+CSRF+审计；前端确认弹窗沿用。
- 节点面板：发现列表、已连接节点、来源、权限、指纹、隧道端口表（可改）、重连/忘记。
- 登录层：用户名 + 口令；口令留空按钮文案「只读进入」；只读会话下写按钮禁用并提示。
- 401 仍弹门禁；不引入 localStorage token。

### 4.7 兼容与迁移

- 用户补充授权（2026-11-16）：不必保留现有配置，允许重写 `services.json` 与迁移；
  本机与远端正在运行的实例可停止用于测试。此授权不改变版本与验收标准，只放宽迁移约束。
- 1.2.0 增量：旧接口、旧配置、旧配对、旧中继全部保留；新字段缺省关闭。
- 旧 `.state` 直接可用；账号未创建时 mesh 关闭，面板给出创建入口。
- 版本同步点：`monitor_server.py` 的 `SERVER_VERSION`、`mozunitor/__init__.py` 的 `__version__`、
  两个自测横幅。
- 迁移文档：`docs/MESH-TUNNEL.md` 含「从 1.1 的 peers.list/relay 迁到 mesh」步骤。

## 5. 边界情况

- 发现：广播被防火墙拦截 → 手动添加地址可用；多网卡 → 逐网卡发送；来源在公网 → 丢弃；
  报文超大/畸形 → 丢弃并计数；同一节点 id 来源变化 → 以最新地址为准并记审计。
- 认证：nonce 过期/重用 → 401；用户名不一致 → 403；口令错误 → 读级会话或 401（按请求）；
  连续失败 → 429 + `Retry-After`；对端证书变化 → 拒绝并提示「忘记节点后重连」。
- 隧道：目标服务未监听 → 502 并记 `last_error`；端口全被占 → 面板报错不静默；
  节点离线 → 端口保留、连接失败、面板显示离线；重连 → token 过期自动重认证；
  并发超限 → 429；服务被删除/取消 expose → 下一次刷新撤端口并断开连接。
- 契约：`interface` 缺类、`unsupported` 为空、`mesh.expose` 无 target、适配器未知、
  路径越界 → 校验失败并列出全部错误（不静默取第一条）。
- 旧路径：1.1 配对/中继/forwards 与 mesh 同时存在时互不干扰；同端口冲突时 mesh 顺延，
  不动 1.1 的显式监听。
- 权限：read 会话不能开隧道、不能写；admin 路由仍只允许本机；mesh 会话不能访问 admin。
- 空数据：无账号 → mesh 关闭；无节点 → 空列表面板；无 exposed 服务 → 无端口。

## 6. 验收标准（可运行的 check）

> 每条都要产出「通过/失败」信号。交付时附命令与真实输出，不接受「我跑过了」。

- **怎么跑**：
  - `python tools\security_selftest.py`（原 147 项不得减少，新增项全 PASS，exit 0）
  - `python tools\security_http_selftest.py`（原 55 项不得减少，新增项全 PASS，exit 0）
  - `python tools\mesh_selftest.py`（新增，双实例：发现 → 认证 → 目录 → 隧道 → 断线重连，exit 0）
  - `python tools\service_interface_selftest.py`（新增：合法/非法 interface、unsupported、适配器、
    写审计，exit 0）
  - `python tools\check_bom.py`（改过 `.ps1` 时）
  - `python tools\ui_mesh_check.py`（Playwright/Edge；登录两种会话、节点面板、端口表、高级面板
    读写、无控制台异常；1440×900 与 1280×720 无横向溢出）
- **通过的判据（关键用例，全部必须有断言）**：
  - 账号：同用户名不同口令 → 只读；同用户名同口令 → 控制；不同用户名 → 认证失败；
    口令/用户名不以明文出现在任何日志或响应。
  - 发现：合法广播被接收；公网来源/超大报文/过期时间戳被丢弃；Tailnet 枚举只取 `100.64/10`。
  - 认证：nonce 一次性；失败 5 次后 429；指纹变化拒绝；旧 1.1 配对仍通过。
  - 目录：只返回 `expose=true` 的服务；read 会话取目录 200、开隧道 403；write 会话开隧道 200。
  - 隧道：HTTP GET 经隧道返回上游内容；大响应与半关闭不丢字节；WS 升级可透传；
    目标未监听 → 502；并发超限 → 429；节点重启后 B 自动重连并恢复端口。
  - 端口：默认沿用；冲突顺延；面板覆盖生效并落盘；留空回默认。
  - 契约：缺 lifecycle 一类 → `interface_invalid` 且错误含路径；`unsupported` 空串 → 拒绝；
    合法 interface 的 `json_file` 写、`http_json` 写、`script` 写各一条审计记录。
- **证据要求**：交付说明里逐条贴「命令 + 输出尾部」；任一 check 失败则修到通过再交付。

### 自主引擎（执行前和用户拍板）

- **建议**：`/goal`，条件 = 上面四条 selftest（security / security_http / mesh / service_interface）
  全部 exit 0 且原有用例数不减少，外加 `ui_mesh_check.py` 全 PASS；每轮把真实输出贴进对话。
- 备选：不挂引擎（人盯）、Stop hook（四条测试命令任一失败就阻止收尾）、Dynamic Workflow
  （发现/认证/隧道/契约四条线并行）。
- **无人值守跑完后的复查**：独立 context 的 subagent 对着本 SPEC 与 `git diff` 逐条核对，
  只报影响正确性或越出范围的 gap。

## 7. 端到端验证步骤

1. 起两个隔离实例（不同端口、临时 `.state`，HTTPS 网络入口 + `127.0.0.0/8` 白名单）：
   A 注册一个 stub 服务（`interface.mesh.expose=true`，target 指向本地 HTTP stub）。
2. B 首启创建账号（用户名/口令与 A 一致）→ 面板「节点」出现 A（来源 LAN/Tailnet）。
3. B 登录控制会话 → 节点列表显示 A 的权限与指纹 → 端口表出现 `127.0.0.1:<port>`。
4. `curl http://127.0.0.1:<port>/` 经隧道返回 stub 内容；A 面板 `mesh.tunnels` 出现连接与审计。
5. 用不同用户名再起 C：能发现 A，但读取/隧道均被拒；用同用户名错误口令：只能读、不能开隧道。
6. 在 B 的 A 服务详情里打开高级面板：读到声明数据；改一个 `json_file` 字段 → 服务配置文件变化 +
   `security.jsonl`/`actions.jsonl` 出现审计；填非法值被拒。
7. 停 A 再起 A：B 的端口在重连后恢复，隧道重新可用。

## 8. 分期与交付顺序

- **P1 账号与登录**：account.py、登录/初始化扩展、前端门禁；check：security_selftest 账号用例、
  security_http_selftest 登录/只读/控制用例。
- **P2 发现与认证**：discovery.py、mesh.py、`/api/mesh/*`、节点面板；check：mesh_selftest 前半
  （发现、认证、拒绝、限流）。
- **P3 服务契约与高级面板**：interface 校验、适配器、诊断 UI、帮助文件与 schema；
  check：service_interface_selftest + ui_mesh_check 面板部分。
- **P4 隧道与端口**：隧道代理、端口分配/覆盖、重连、帮助文件场景示例；check：mesh_selftest
  隧道部分 + 端到端步骤 4/7。

每期独立可验收；P3 的 `mesh.expose` 是 P4 的输入，顺序不可调换。

## 9. 风险与未验证项

- 用户名当只读密钥：若用户把用户名设成可猜词（如 `admin`），同网段可被只读；文档与 UI 必须警示。
- LAN 广播在 Windows 防火墙/多网卡下的实际可达性未验证；验收里用手动地址兜底。
- Ollama / DSH 经隧道后的真实行为未验证（需在端到端步骤里实测，尤其是长连接与流式响应）。
- 自签证书 + TOFU 的首次连接仍可能被同网段主动攻击者抢跑（与 1.1 的配对码模型风险不同）；
  首次认证后的指纹钉住可阻止后续替换。
- 1.2 增量导致新旧两套节点模型并存，面板需要清楚区分「配对节点」与「mesh 节点」。
