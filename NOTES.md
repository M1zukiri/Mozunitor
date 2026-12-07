# NOTES · Mozunitor

## 当前状态（2026-11-15）

- 版本 **1.1.6**（A=1 固定；A/B 只在用户要求升阶段时改，日常功能/修复走 C 位）。单 Windows 桌面应用。
- 开发分支 `refactor/security`；设计依据 `docs/SPEC.md`，硬约束 `AGENTS.md`，使用说明 `README.md`。
- 生产实例：本机 `个人\Mozunitor-prod`、M1K `***REMOVED***` 均已换 1.1.6 exe；节点互联双向在线。

## 进度记录

### 2026-11-13

- 切换开发基线：本仓库 clone 自 `github.com/M1zukiri/Mozunitor`（main 含 1.0.0 之后的 README 与
  Gradle wrapper 修正），从 `main` 新建分支 `refactor/security`。1.0.0 代码即旧内部 3.5.3 的脱敏快照，
  安全重构工单继续适用，版本体系改为 1.x；旧 3.5 仓库已冻结为存档（tag `v3.5.4-archive`）。
- 1.0.0 基线冒烟：隔离实例（临时配置，端口 8091）`GET /` 200、`GET /api/state` 200，后端启动正常。
- P1（C 位 **1.0.1**）：`mozunitor/security/` —— scrypt 口令、Ed25519 节点身份 + launch token / 本地
  token（含 ACL 收紧）、服务端会话（HMAC Cookie、滑动 TTL、吊销）、声明式路由表（scope / listener /
  CSRF / Content-Type）、Origin / Host / CSRF 校验、登录限流、安全审计（脱敏 JSONL）；
  `tools/security_selftest.py` **79 项全 PASS**。HTTP 管线尚未接入（P2）。
- P2（C 位 **1.0.2**）：HTTP 管线接入 —— 所有 `/api/*`（含回环）统一过 `SecurityState.authorize()`；
  旧 `?token=` / `/api/auth` / `/api/credentials` → 410；新增 `/api/setup/*`、`/api/session*`、
  `/api/security`、`/api/devices`；CSRF / Origin / Host / Content-Type 校验与安全响应头；壳经 URL
  片段注入 launch token。`tools/security_http_selftest.py` **21 项全 PASS**；Playwright 冒烟：
  setup → 面板 → 刷新会话保持、无 JS 异常。
- P3（C 位 **1.0.3**）：网络 listener + 自签 TLS —— `mozunitor/tls.py`（ECDSA P-256、
  SAN 覆盖主机名与绑定 IP、ACL 收紧、指纹）、`mozunitor/net/listeners.py`（模式/绑定/CIDR 校验、
  Windows 网络类别判定、Public 拒绝开启、`NetworkServer`）；`SecurityState` 增加网络来源校验、
  网络端口与 Host/Origin 适配；`/api/security` 返回网络状态与证书指纹，`POST /api/security/network`
  实现开关/改绑定/CIDR/轮换证书并写回 `listen.network`；设置页新增「安全」分节（网络开关、模式、
  绑定、CIDR、指纹、活动会话、改口令）；管理员口令登录签发 admin 会话。自检：unit **108 项**、
  HTTP **35 项** 全 PASS；Playwright：设置页安全分节可见、开启 HTTPS 后指纹展示、非白名单来源 403、
  配置写回验证通过。
- P4（C 位 **1.0.4**）：设备配对 —— `mozunitor/security/pairing.py`（一次性配对码 5 分钟 TTL、
  设备记录只存 token 哈希、吊销）；`SecurityState` 接受 `Authorization: Bearer` /
  `X-Mozunitor-Device-Token` 设备 token（read/write），配对与吊销写审计；`/api/devices`、
  `/api/pair/start`、`/api/pair/complete`、`/api/devices/revoke` 上线；设置页「安全」分节可生成
  配对码、查看与吊销设备。自检：unit **128 项**、HTTP **42 项** 全 PASS；Playwright：配对区可见、
  配对码生成展示、无 JS 异常。
- P5（C 位 **1.0.5**）：节点互联 —— `mozunitor/security/nodes.py`（节点配对记录、入站 token
  哈希、出站 token、钉证书指纹的 HTTP(S) 客户端）；`SecurityState` 接受节点 token（via=node、
  write 权限），`/api/nodes*` 与配对接口上线；mesh 拉取/转发改走节点 token + 指纹钉住，未配对
  一律 401；设置页「安全」分节可配对节点/生成节点配对码/解除；节点令牌替换掉已失效的用户名+HMAC
  通道。自检：unit **139 项**、HTTP **50 项** 全 PASS（含双实例配对后 mesh 拉取、未配对 401）。
  forwards 短 TTL ticket 仍待补。

### 2026-11-13 · P6（B 位 **1.1.0** 完成）

- 版本升到 **1.1.0**（B 位）：`monitor_server`/`mozunitor.__version__` 同步，
  新增 `docs/SPEC.md`（架构与不变量）、`docs/MIGRATION-1.1.md`，README 更新为新认证模型。
- 构建与验证：便携 exe（PyInstaller onefile，约 67 MB）在隔离目录启动通过（生成
  services.json/.state/logs，回环 8090 `needs_setup=true`）。

### 2026-11-13 · 1.1.1（forwards ticket 收尾）

- `forwards` 改为短 TTL ticket：`POST /api/forward/ticket` 签发（60 秒、限次、绑定服务与来源
  CIDR），代理只绑网络入口 IP；首个请求核销后把 ticket 下发为 HttpOnly Cookie，子资源复用；
  无 ticket 401。运行时开启网络入口也会拉起转发代理（按端口幂等）。
- 自检：unit **147 项**、HTTP **55 项** 全 PASS（新增转发 ticket 生命周期与真实代理访问）。

**1.1.1 发布产物**（纯 ASCII 路径重建）：
- `Mozunitor-1.1.1-portable.exe` 28,139,772 B，
  sha256 `15bd713e1b2fe84f043193264945b20bd2f2184a15dba7fb826a647985116f5c`
  （exe 体积因排除未用的 PyQt5/pygame/tkinter 等模块从 70 MB 降到 28 MB；隔离目录启动验证
  `version: Mozunitor/1.1.1`）。
- 产物在 `temp/release-1.1.1/`；GitHub Release 上传仍需仓库 token，留给用户完成。

### 2026-11-13 · M1K ↔ 本机节点互联实测（1.1.1）

- 部署方式：M1K 用其 Windows Python 3.11（已装 cryptography）+ 同版本源码到
  `D:\Mozunitor-1.1-test`，由 WMI 拉起的 `start-test.cmd` 保持进程不被 SSH 会话回收；
  本机用公开树源码 + 临时 state（`temp/mesh`）。M1K 旧面板仍在 `0.0.0.0:8090`，未动。
- 测试端口：本机 local 8092 / tailnet `***REMOVED***:8443`；M1K local 8091 / tailnet
  `***REMOVED***:8444`，均 `allowed_cidrs: 100.64.0.0/10`。
- 节点配对成功（一次性配对码 → 节点 token；TLS 自签证书指纹钉住），双向 mesh 拉取验证：
  本机 `/api/state` 看到 M1K 在线、M1K `/api/state` 看到本机在线，双方 `/api/nodes` 均含对端。
- 未改防火墙与自启动；8444/8091 只是测试端口。远程 GUI（托盘/窗口）在这条路径上未验证，
  本次只跑后端。

### 2026-11-13 · 1.1.0 首次构建（历史记录）
- 发布产物（1.1.0，重建于纯 ASCII 路径）：
  - `Mozunitor-1.1.0-portable.exe` 70,670,860 B，
    sha256 `d39d044c4428d91fa285a62ceffbf9f7f1478794b1cfeeed8e80c61feb0aee67`
    （隔离目录启动验证：version `Mozunitor/1.1.0`，回环 8090 `needs_setup=true`）。
  - 产物在 `temp/release-1.1.0/`（不在版本库内）；GitHub Release 上传需要仓库凭据，
    本机未配置 token，留给用户在网页/`gh` 完成。
- 构建注意：exe 直接用 PyInstaller 默认路径即可。
### 2026-11-14 · 1.1.x 公开树补回 ops 工具链（exe 实测）

- `app.py` 启动取端口改用 `monitor_server.LOCAL_PORT`：旧写法只认 `listen.port`，而设置页
  保存网络配置后 `listen` 变成 `{local, network}`，exe 会因此静默退出（窗口化无控制台）。
- 从存档树移植到公开树：`tools/ops/`（7 个脚本）、`tools/update.py`、
  `tools/reload_panel.py`、`tools/check_bom.py`。脱敏与适配：
  - `m1k-bonsai/status.ps1` 不再写死地址，改读 `MOZU_BONSAI_BASE`；`services.json` 的 op
    声明可带 `env`，由 `run_script_op` 下发给脚本。
  - `_panel-lib.ps1` 的 `Get-MozuRoot` 优先 `MOZU_ROOT`（打包后脚本在临时解包目录）。
  - `update.py` 更新源改为公开仓库 URL，版本正则兼容 `SERVER_VERSION` 写法；
    `reload_panel.py` 读 `listen.local.port`，就绪判据改 `GET /`。
- 实测（源码实例 8096 + 打包 exe 各一轮）：`/api/state` 正常下发 5 个服务的 ops；
  `flclash net`、`sillytavern diag`、`m1k-ollama vram`、`m1k-bonsai status` 均返回 sections，
  连不上时如实报错；`panel status` 走通 `update.py --status`（本机代理关闭时正确报远端不可达）。
- 已知限制：exe 安装目录没有 `tools/update.py` 与 `tools/reload_panel.py`，打包版
  `panel status` 会如实报找不到脚本；exe 下的「自更新/重载」需要单独设计 —— 单文件 exe
  应下载 Release 资产，而不是同步源码文件。
- `tools/check_ops.py` 未移植（依赖旧前端夹具与 Edge/Playwright，与新前端不匹配）；
  `check_bom.py` 已可用，7 个 ops 脚本 BOM 全 OK。安全自测仍全 PASS（147 / 55）。
### 2026-11-14 · 1.1.x 生产首启演练（exe，8090/8443）

- 正式目录 `Mozunitor-prod`（exe + 真实 21 服务配置），配置显式走 tailnet 入口：
  local `127.0.0.1:8090`、network `***REMOVED***:8443`、CIDR `100.64.0.0/10`；
  转发 8102–8105 绑定 tailnet 地址。演练时暂时清空 peers、关闭 relay、去掉 keepalive，
  避免触发 M1K 侧服务拉起。
- 实测：本地/HTTPS 均 200；未登录 `/api/state` 401；8000 段外的转发端口无 ticket 401；
  `POST /api/forward/ticket` 签票后带 `?mozu_ticket=` 可代理到 gemini（返回模型列表）。
  21 服务、4 组、tier 统计与真实运维配置一致；`/api/state` 里 7 个脚本 op 全部在列。
- 演练中发现并修复：本机 WLAN 属「公用网络」，旧 `listen.host=0.0.0.0` 迁移会挑到
  203.0.113.9（Public）→ `ensure_allowed` 拒绝开网络入口，但旧代码仍把网络配置报成
  已启用、且提前开了转发代理端口。修复：迁移时优先选非 Public 地址（LAN 不可用退到
  tailnet）；启动失败时真正关闭网络配置，并改为在网络入口起好之后才开转发代理。
  154/55 两类安全自测仍全 PASS。
- 首启初始化已完成（管理员口令由用户在窗口内设置）；证书指纹
  `FINGERPRINT-REDACTED`。
- 待办：重建 1.1.2 exe（含 app.py / 迁移 / ops 修复）、恢复 relay 与 keepalive、
  按 1.1 节点配对重新接入 M1K、配自启动与旧面板退役。
### 2026-11-15 · 本机转正式生产 + M1K 预演实例

- 本机生产实例 `Mozunitor-prod`：新 exe（含 app.py / 迁移 / ops 修复）+ 真实配置，
  local `127.0.0.1:8090`、network `***REMOVED***:8443`、转发 8102–8105；
  管理员口令已由用户设置，证书指纹
  `FINGERPRINT-REDACTED`。
- 启动项：开始菜单启动快捷方式 `Mozunitor.lnk` 已从存档树 `start-monitor-hidden.vbs`
  改指 `Mozunitor-prod\start-mozunitor.cmd`。旧计划任务 `Mozunitor-Backup` 仍指向存档树。
- relay 与 keepalive 已恢复：5 条中继（11434/11435/8000/18090/19387）全部建立隧道并纳入保活；
  `m1k-bonsai`、`m1k-campus` 也在保活列表。上游服务没起时探测如实显示 down。
- M1K 预演实例：exe 与配置已上传 `***REMOVED***`（旧面板 `D:\Mozunitor` 未动），
  暂用 local 8092 / tailnet `***REMOVED***:8444`，13 个服务加载正常，
  证书指纹 `FINGERPRINT-REDACTED`，
  初始化口令待用户在浏览器完成。
- 下一步：M1K 完成初始化 → 双向节点配对 → 停旧面板、换到 8090/8443、恢复 relay 监听、
  配自启动；再重建 1.1.2 发布。
### 2026-11-15 · 1.1.2：节点指纹互钉 + 双机生产切换

- 版本 1.1.2（B 位）：节点配对时双方都记录对端证书指纹 —— 此前只有发起方记录，
  接收方记录是空的，等于少一重校验。
- 本机生产实例换成 1.1.2 exe；M1K 由旧源码面板切到 1.1.2 exe：
  - 旧面板进程已停；计划任务 `Mozunitor` 改为 `cmd.exe /c "***REMOVED***\start-mozunitor.cmd"`。
  - 新配置：local `127.0.0.1:8090`、network tailnet `***REMOVED***:8443`，
    relay listeners 21434/21435/28000/29387（127.0.0.1），保活 `campus`。
- 双向节点配对成功并互钉指纹：本机记录 M1K `FINGERPRINT-REDACTED:C9`，M1K 记录本机
  `FINGERPRINT-REDACTED`；双向 `/api/state` 对端 online=true，M1K 13 个服务、
  本机 26 项（含 5 条中继）正常。
- M1K 首启初始化待用户在浏览器完成（setup code `SETUP-CODE`）；本机已完成。
- 发布产物 `Mozunitor-1.1.2-portable.exe` 28,189,559 B，
  sha256 `422009f6870cdaf5c41f99825f62944fb2be4dc7455c0e3c37c4b9a936330bae`。
- 待办：M1K 初始化口令、旧目录与备份任务收尾。
### 2026-11-15 · 1.1.3：无桌面机器允许从网络入口完成初始化

- 问题：`/api/setup/status` 与 `/api/setup/complete` 原来限定 loopback，M1K 这类无桌面
  机器的浏览器只能走 tailnet 网络入口 → 初始化状态读不到、登录报「尚未完成初始化」，
  用户卡在登录页无法完成首启。
- 处理：初始化流程允许网络入口（`authz` 里 listener 由 local 改 any），
  `complete_setup` 按来源地址限流（与登录同机制），网络入口下发的会话记为 network
  且 Cookie 带 Secure；初始化完成后重复调用仍返回 409。
- 自测同步更新：core 全 PASS、http 全 PASS（新增「网络初始化状态可读 / 完成后拒绝再次初始化」）。
- 1.1.2 发布资产不含此修复，留给 1.1.3 一起发。

**1.1.3 发布产物**（2026-11-15）：
- `Mozunitor-1.1.3-portable.exe` 28,189,892 B，
  sha256 `9d197cf95b45c07fab49ad359f1b1db3dfcf04743d2d4ad01296857d8e3e7504`；
  本机与 M1K 生产实例均已换成该版本。
- Release: https://github.com/M1zukiri/Mozunitor/releases/tag/v1.1.3（仅 exe）。
### 2026-11-15 · 1.1.4：初始化只设管理员口令（移除 setup code）

- 用户决定去掉一次性 setup code：初始化只凭管理员口令（≥8 位，两次输入一致），本机壳内
  与网络入口都能完成；仅 `needs_setup` 时可用，完成后一律 409。
- 影响与取舍：网络入口在白名单来源内、未初始化时任何客户端都能抢先完成初始化
  （启动日志会打印这条提示）。这是为「单应用 + 一个口令」付出的代价，已按用户选择执行。
- 同步：前端门禁只显示「口令 / 确认口令」，后端去掉 `setup_code` 与 `MOZU_SETUP_CODE`，
  SPEC / MIGRATION / README 相应改写；core 与 http 自测全 PASS。
- 1.1.3 发布资产仍带 setup code 流程，1.1.4 起以口令为准。

**1.1.4 发布产物**（2026-11-15）：
- `Mozunitor-1.1.4-portable.exe` 28,220,223 B，
  sha256 `f78f5eee46c1044fcb2547ed8567d41b34f7e5ba81c0feaf5861e6d853a655f1`；
  本机与 M1K 均已换成该版本。
- Release: https://github.com/M1zukiri/Mozunitor/releases/tag/v1.1.4（仅 exe）。
- M1K 在 1.1.3 阶段已完成初始化（18:32:45，来源 ***REMOVED***），1.1.4 升级后沿用该口令。
### 2026-11-15 · 结构与文档收敛

- 只保留活跃项目 `个人\Mozunitor`（19 MB）与运行中的部署目录 `个人\Mozunitor-prod`；
  旧存档树 2.8 GB（含 `.git` 与 v3.x tag）按用户授权删除。
- 仓库移除 `mobile/` 与手机相关文档；删除构建/临时产物（`temp/`、`dist/`、`build/`、`logs/`、
  `.state/`、`__pycache__`、旧 `Mozunitor.spec`）与旧启动器（`start-monitor.bat`、
  `start-monitor-hidden.vbs`）、旧界面截图；`.gitignore` 同步清理构建规则。
- `tools/reload_panel.py` 改为优先拉起 `Mozunitor.exe`（源码安装退回 `app.py`）；`tools/update.py`
  去掉已删除启动器的保护项与 `deploy/` 跳过项。
- 计划任务 `Mozunitor-Backup` 指向已删除的存档脚本，已删除该任务。
- 重写 `AGENTS.md` 为 1.1.4 事实（架构 / 安全 / ops / 进程 / 保活中继 / 构建发布 / 测试 / 平台坑）；
  README、SPEC、MIGRATION、`services.example.json` 同步到桌面端现状。
### 2026-11-15 · 应用图标与品牌标识

- 图标母版定为 `mozunitor/branding.py` 的 16×16 像素图：壳体底色 + 面板浅青四角取景框
  + 居中琥珀状态点（`#0b0e0f` / `#a9d5cf` / `#d9a441`），只按整数倍最近邻放大。
- 窗口/托盘 ICO 改为每次启动按母版重写 `.state/mozunitor.ico`（多尺寸 16/32/48/64/128/256，
  每帧独立渲染成 PNG 再拼 ICO，避免 Pillow 缩放糊掉像素图）；`static/icon.svg` 由
  `tools/make_icon.py` 从同一母版生成，`index.html` 用它作 favicon。
- exe 构建加 `--icon temp\mozunitor.ico`（先跑 `tools/make_icon.py --ico`），资源管理器与
  快捷方式图标与面板一致。
- 顺手修 `Handler.server_version` 里写死的 `Mozunitor/1.0.2`：响应头 `Server` 现随
  `SERVER_VERSION`（`tools/update.py` 的版本正则大小写不敏感，仍能从该常量解析）。
### 2026-11-15 · 1.1.5 检查点：前端重做（图标交互 / 详情右栏 / 服务图标）

- 依据用户对 `panel-main` 快照的 7 条批注（`temp/ui-review/annotate/`，快照与批注不入库）：
  页头标识换成应用图标的动态版、点卡片开详情并删行内「详情」按钮、删关闭失效的按钮与两段说明文案、
  每行加服务图标、标题与统计改写。
- 页头图标：16×16 网格（与 `mozunitor/branding.py` 同源）内联 SVG，中心方块按核心/常驻异常显示红/黄，
  正常为绿，按像素步进在框内游走；保留闪烁光标；双击按「核心 → 常驻」循环定位异常行并高亮。
- 详情右栏改为可折叠：默认收起让列表占满宽度，点行展开，`Esc` 或「›」收起；窄屏仍是全屏覆盖层。
  原「关闭」按钮在宽屏点了也不消失，根因是 `.side` 只在窄屏用 `.open` 控制显隐。
- 移除与状态条重复的 KPI 行，计数（在线设备 / 本机服务 / 本机异常）收进「服务总览」标题行；
  行内不再渲染置灰的「不可重启」占位按钮，行内只留真正可用的终止/重启。
- 新增 `static/js/icons.js`：8 类 16×16 像素图标（面板/模型/数据库/网络/终端/Web/工具/通用），
  先按 id 与名称、再按角色说明推断；`services.json` 可选 `icon` 字段覆盖，后端 `build_view` 透传。
- 视觉细节：状态条与分组头压扁、卡片密度与字号重定标、选中行统一深墨文字、窄屏按钮尺寸与覆盖层修正；
  `theme.css` 未改。设置页「移动端」文案改为「窄屏」。
- 验收：核心自测 147 项、HTTP 自测 55 项全 PASS；Playwright（Edge headless）16 项前端断言全 PASS，
  1440×900 / 1280×720 截图无横向溢出，窄屏覆盖层与瞳孔动画实测生效。

### 2026-11-16 · 1.1.5 检查点：主题切换（海军蓝 / 暗夜色 / 极简灰）

- 用户从 5 套候选配色里选了 3 套：海军蓝·五色（第 3 组）、暗夜色·五色（第 1 组），并要求补一套纯灰；
  「极简灰」用无色彩系三支中性色（暗夜色 #4a444b / 珍珠灰 #acacab / 贝色 #ece6e1）中和成纯灰实现。
- 结构：`theme.css` 保持 industrial-pixel-ui 原样；新增 `themes.css` 以 `html[data-theme]` 重映射 token，
  新增 `themes.js` 管选择与本设备记忆；`index.html` 头部内联脚本先落 `data-theme` 防闪屏；
  设置页「常用 → 主题」四张色卡，点选即时生效、刷新保持。
- 新 token：选中行 `--sel / --sel-ink`（深色选中底不再用深字）、页头瞳孔 `--mark-ok/-warn/-bad`
  （深壳上仍可辨）、徽章小字改走 `*-ink`（浅纸面 AA）。
- 对比度：四套主题正文 12.1–13.4:1、次要 4.7–5.9:1、小字 4.5:1 以上、选中行字 8.7:1 以上；
  页头瞳孔与壳底 ≥3:1。主题只存 `localStorage`，不写 `services.json`。
- 验收：核心自测 147 项、HTTP 自测 55 项全 PASS；Playwright 主题 9 项 + 原前端 16 项断言全 PASS，
  1440×900 / 1280×720 无横向溢出。

**1.1.5 发布产物**（2026-11-16）：
- `Mozunitor-1.1.5-portable.exe` 28,139,423 B，
  sha256 `55e32f5a2747d10b78d97d56ed3b59378ad7bc4266d65f34f600288a50c1d99f`；
  本机与 M1K 均已换成该版本，两端节点互认在线。
- 旧 exe 备份在 `temp/deploy-backup/`（1.1.4 本机与 M1K 各一份，已 gitignore）。
- Release: https://github.com/M1zukiri/Mozunitor/releases/tag/v1.1.5（仅 exe）。

### 2026-11-16 · 1.1.6 检查点：监控与控制审计

- 全量核查本机 21 项服务 + 5 个中继：只读面板 54/54 可取数，只读脚本 5/5 可跑，
  参数适配器 rag / sillytavern / ollama 读到真实值；节点双向在线。
- 发现并修复：
  - `m1k-campus` 保活风暴：看板取对端自评「up」而保活只看本机任务状态（任务跑完变 Ready 即判 down），
    每 15 秒执行一次 `schtasks /run campus-auto-login`，8 小时累计 3378 条动作。已在本机与 M1K 配置里
    去掉该任务的 keepalive；修复后 0 新增动作。周期性任务本不该被「保活」。
  - `dsh` 配置端口过期：probe/pid_ref/restart 仍写 19387，DSH Web 实际 11506（401 属正常）。
    已改本机配置；同时按端口取 pid 时排除 ssh 转发进程，不再把中继隧道显示成服务本体。
  - `relay-dsh` 链路断：本机 19387 → M1K 29387 → M1K 127.0.0.1:19387，而 M1K 只有 3081 在听。
    已把 M1K 的 relay 监听目标改为 127.0.0.1:3081，中继恢复 200。
  - `relay-panel` 假红：隧道正常，但探针打 `/api/node` 返回 403；改探 `/api/setup/status` 仍被 Host
    校验拒（Host 是 127.0.0.1:18090）。probe 新增可选 `headers`，配置带 `Host: 127.0.0.1:8090` 后为 200。
- 控制实测（用户授权，写操作均记动作日志）：tempokiri 启动 3.5s / 停止 5.3s 均成功；
  sillytavern 重启 8.2s 拉起（HTTP 401 属正常）；flclash 重启 4.5s 恢复 7890，gemini 依赖随之恢复；
  uu-local 重启服务成功但 `GameViewerServer` 进程仍未出现（UU 客户端未运行，属真红）。
- 部署：1.1.6 exe 28,137,936 B，sha256 `4b522f18…df2caa`；本机改用 WMI 脱离 Job 启动
  （此前从 shell 拉起会把面板放进带 KILL_ON_JOB_CLOSE 的 Job），M1K 用计划任务。双端 1.1.6，
  节点在线；终态 20/21 在线（仅 uu-local 红），m1k-campus 无保活动作。
- 配置改动备份在 `temp/audit/backups/`（本机与 M1K 各一份，已 gitignore）。
- M1K 侧按用户要求改法：`dsh` 改成进程探测桌面 `DeepSeek Harness`（不再盯已不监听的 19387），
  并新增 `dsh-remote` 条目监控面板中继监听 `127.0.0.1:29387`（→ Pocket 3081，供本机 relay-dsh 消费）。
  M1K 面板现 `dsh`/`dsh-remote`/`pocket` 全绿，本机对端快照同步可见。

### 2026-11-16 · 1.2.0：账号互联 / mesh 隧道 / 服务接入契约

- 依据 `docs/SPEC-1.2.md`；分支 `feat/1.2-mesh`。用户授权：不必保留现有配置、可停运行实例、
  可大范围重构与测试。版本 **1.2.0**（B 位，增量：1.1 配对码/设备配对/SSH 中继保留）。
- 交付：
  - 账号与身份：`mozunitor/security/account.py`（PBKDF2 读/控制密钥 + scrypt 登录记录）、
    `security/mesh.py`（`mozm_` 会话、一次性挑战、peer 记录与 TOFU）；本地登录两级
    （用户名=read、用户名+口令=admin）。
  - 发现与互联：`mozunitor/mesh/discovery.py`（LAN UDP 38090 + Tailnet 枚举，凭据不上广播）、
    `client.py`（挑战应答、目录、字节流隧道）、`tunnel.py`（本机端口、端口顺延/覆盖/持久化）。
  - 接口：`/api/mesh/announce|challenge|authenticate|services|tunnel` 与
    `/api/account`、`/api/mesh/connect|forget|port`；`/api/state.mesh`、`items[].interface`。
  - 服务契约：`mozunitor/services/contract.py` + `tools/validate_services.py` + JSON Schema；
    `interface` 四类生命周期必填（`unsupported` 显式）、`mesh.expose`、`advanced.panels/settings/actions`
    通用执行；旧字段继续回落。
  - 前端：登录用户名/只读进入、设置「账号与节点」段（账号/候选/节点/手动添加/隧道端口）、
    详情「接口诊断」、只读与无效 interface 的写控件禁用。
  - 文档：`docs/SERVICE-INTERFACE.md`、`docs/MESH-TUNNEL.md`、`docs/examples/*`；
    README/AGENTS 同步到 1.2.0。
- 验收（本机实跑，2026-11-16）：
  - `python tools/security_selftest.py` → 186 PASS / 0 FAIL，exit 0
  - `python tools/security_http_selftest.py` → 69 PASS / 0 FAIL，exit 0
  - `python tools/mesh_selftest.py` → 19 PASS / 0 FAIL，exit 0（双写权限、只读、跨用户拒绝、
    端口顺延/覆盖、忘记后撤端口、节点重启后重连）
  - `python tools/service_interface_selftest.py` → 17 PASS / 0 FAIL，exit 0
  - `python tools/ui_mesh_check.py` → 10 PASS / 0 FAIL，exit 0（Edge headless，1440×900/1280×720）
  - `python tools/validate_services.py --config services.example.json` → 4 服务全通过，exit 0
- 已知限制：1.2.0 便携 exe 未重建；真实部署 `services.json` 未迁移（用户允许重写，按
  `docs/MESH-TUNNEL.md` 逐台配账号与 `interface`）；LAN 广播只在同机隔离实例验证，跨物理机
  与 Windows 防火墙放行需实机再验；发现候选 TTL 调为 90 s 以覆盖 60 s Tailnet 枚举周期。

## 2026-11-16 · 1.2.0 部署与「添加设备」入口

- 远端 M1K：1.1.6 → 1.2.0（备份 `Mozunitor-1.1.6.exe`、`services-1.1.6.json`；`security.json`
  未动，旧管理员口令保留；补 `.state/account.json`）；新增 `mesh` 段与 `panel` 的
  `interface.mesh.expose`。M1K 侧自检通过：版本 1.2.0、14 服务、账号、网络入口 8443、mesh 目录。
- 本机生产：1.1.6 → 1.2.0（备份 `temp/local-prod-backup/`），使用同一 mesh 账号；
  `/api/state` 26 items、mesh enabled，旧口令仍可登录。
- 主页设备栏底部新增「添加设备」：候选来自 LAN/Tailnet 发现，有未连接候选时按钮带红点；
  弹窗含候选列表、手动 `IP:端口`、连接/重新认证与账号/网络入口引导；连接成功后经 mesh 会话
  把对端快照拉进设备栏（`effective_peers`/`_peer_call` 在无旧节点 token 时走 mesh token）。
- 修复：发现不再把自身公告列为候选。
- 验证（本机）：security 187 PASS、http 69 PASS、mesh 20 PASS（含“设备栏经 mesh 拉取对端快照”）、
  service_interface 17 PASS、ui 15 PASS（含添加设备入口/弹窗/只读禁用）。
- 待办：M1K 当前 Tailscale offline，到机后执行防火墙放行（用户已授权：删 `mozunitor` 入站
  Block、加 TCP/UDP Allow），并重装本次构建做真机连接验证；M1K 侧仍是前一版 1.2.0 构建，需同步。

## 2026-11-17 · 托盘会话自动续期

- 现象：托盘窗口隔夜后弹登录层。原因：会话 TTL 30 分钟，而 launch token 只在页面首次加载时
  交换一次；隔夜后轮询 401，旧逻辑直接弹登录。
- 修复：`static/js/api.js` 在页面内存保留 launch token，`authFetch` 遇 401 先静默调用
  `/api/session/launch` 续期再重试；登录层文案说明「托盘窗口自动登录，浏览器直接访问需口令，
  本机只留口令按旧路径」。
- 验收：`ui_mesh_check` 新增「壳：launch token 自动登录」「壳：会话过期后自动续期」两断言，
  17 PASS；本机生产 1.2.0 重启后 `launch_ok` 已记录。
- 同日 M1K 重新上线后完成真机验证：本机 → M1K 认证为 write，`panel` 隧道落在本机 `8091`，
  `GET /` 返回 200；M1K 侧对端记录为 `m1kbox-pc|https://***REMOVED***:8443`，不再包含自身。
- 修复 mesh 地址与自愈：认证报文上报本机网络入口地址（旧实现误报对端地址，导致对端把本机
  URL 记成自己）；启动时清理自身记录/本机地址记录；忘记节点后同步移除设备栏旧快照；隧道
  巡检不再按上次 online 过滤，对端重启后凭账号自动重建端口（无需手动连接）。
- 最终测试：security 188、http 69、mesh 22、service_interface 17、ui 17、mesh_discovery 16，全部 PASS。

## 2026-11-17 · 发现/连接/窗口测试补齐

- 新增 `tools/mesh_discovery_selftest.py`：双实例端到端 —— A 收 B 公告进入候选 → 自身公告被过滤 →
  按钮红点 → 添加设备窗口（候选行、手动非法地址提示）→ 连接为 write → B 的 panel 出现在本机端口表
  且 HTTP 200 → 设备栏出现 B → 红点消失。同机无法双绑同一 UDP 端口，测试用 A 单绑 + 测试进程注入
  B 公告，等价覆盖接收/解析/候选路径。
- `security_selftest` 增加「发现：Tailnet 枚举进入候选」：fake lister + fake probe 覆盖
  `100.64.0.0/10` 枚举分支，不发真实网络请求。
- 测试矩阵：`mesh_selftest` 管认证/权限/隧道/端口/忘记/重启自愈；`mesh_discovery_selftest` 管发现与
  添加设备 UI 全链路；`ui_mesh_check` 管入口/弹窗/只读/launch 自动续期；`security_selftest` 管发现
  解析与自身过滤。

## 2026-11-17 · 文件共享（1.3 阶段一：共享、浏览、盘符映射）

- 决策：复用 mesh 隧道（保留服务 `fileshare`，走 `/api/mesh/tunnel` 的字节流，不新增监听、发现或
  认证）；本机用单盘符 + 设备子目录；文件访问一律要求控制级（同口令）；每个共享单独只读/读写；
  双向同步留到阶段二。
- 端点认证：Windows WebDAV 重定向器写大文件时不在新连接上重试 401，Digest 会让 60 MB 写入失败
  且需双倍传输；改为「匿名回环 + 128 位随机路径令牌」，只监听 `127.0.0.1`。
- 系统设置：`HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters\FileSizeLimitInBytes`
  由 50000000 改为 4294967295 并重启 WebClient（管理员，用户授权）。实测 60 MB 读 1.36 s、
  写 1.55 s；真实盘符读写通过。回滚值 50000000（改回同样要重启 WebClient）。
- 实现：`mozunitor/fileshare/{shares,protocol,webdav,mount}.py`；`monitor_server.py` 加 `fileshare`
  隧道分支、`/api/fileshare/*`、启动恢复与退出卸载；`static/js/fileshare.js`、顶栏按钮与窗口。
- 修复：`SecurityState.authorize()` 重新构造 `AuthResult` 时丢了 `node_id/device_id`，mesh 隧道拿不到
  peer 身份，文件共享以 403「缺少节点身份」失败；补回后既有服务隧道的审计 peer 也恢复。
- 测试：fileshare 双实例（读写/只读/越界/离线恢复）、webdav 代理 35 项、UI 30 项；security 188、
  http 69、mesh 22、mesh_discovery 16、service_interface 17、ui_mesh 17 全部 PASS。
- 下一步：阶段二双向同步（冲突副本、删除传播、30 天归档）；exe 打包与版本号待用户确认
  （当前 `SERVER_VERSION` 仍为 1.2.0）。

## 2026-11-17 · 文件共享：WebDAV 单文件上限的授权解锁

- 需求：单 exe、无 Agent 辅助时也能解除 WebDAV 50 MB 上限；默认保持 50 MB，由用户在设置里授权。
- 实现：`mozunitor/fileshare/limit.py` + `app.py --webdav-limit-unlock` 临时子进程。设置 → 文件共享 →
  「解锁上限」用 `ShellExecuteW("runas")` 发起一次 UAC，子进程写注册表并重启 WebClient，父进程读状态
  文件并自动重挂盘符；子进程只接受状态目录下的固定状态路径与固定目标值，不能当任意文件写入口。
- 验证：子进程非管理员分支、非法状态路径（exit 2）、状态回写；`fileshare_selftest` 增加 limit 接口与
  拒绝断言；UI 33 PASS；默认未解锁时窗口顶部提示上限与设置入口。
- 未验证：真实 UAC 点「是」后的完整链路——本机已是解锁状态，设置里按钮显示「已解锁」；在默认 50 MB
  的机器上首次使用时走一遍即可确认。

## 2026-11-17 · 文件共享阶段二：双向同步

- 引擎：`mozunitor/fileshare/sync.py`（SyncStore + SyncEngine）。任务存 `.state/fileshare/sync.json`，
  base 快照 `.state/fileshare/sync/<id>.json`，删除归档 `.state/fileshare/archive/<id>/<日期>/`（30 天）。
  后台 2 s 巡检、同任务 5 s 间隔；推送/拉取/删除/冲突副本/只拉取/离线恢复。
- 协议补 `manifest`（递归清单，entries 相对 `remote_path`）；推送后取远端 mtime 对齐本地，避免每轮
  重复哈希；冲突副本 `原名.conflict-<节点名>-YYYYMMDD-HHMMSS.ext`。
- 接线：`/api/fileshare/sync`（GET 状态、POST add/update/remove/run），`/api/fileshare/state` 带
  `sync.tasks[].progress`；引擎随 `fileshare_start()` 启动、`fileshare_stop()` 停止。
- UI：远端共享行「同步…」创建任务；窗口底部「同步任务」区块显示模式、状态、进度与立即同步/暂停/
  删除；只读会话禁用。`ui_fileshare_check` 47 PASS。
- 测试：`fileshare_sync_selftest` 35 PASS（冲突/归档/只拉取/离线恢复/校验）；`fileshare_selftest`
  增加真实双实例同步（上传、拉取、删除传播、冲突副本、删除任务）全 PASS；全量回归
  security 188、http 69、mesh 22、mesh_discovery 16、service_interface 17、ui_mesh 17、ui_fileshare 47。
- 下一步：exe 打包与两台真机部署、版本号待用户确认；真实 UAC 点击仍需在默认 50 MB 的机器上验证一次。

## 2026-11-18 · 文件共享打磨：共享级快照/归档 + 断点续传与异常交互

- 需求补充：共享目录创建时配置归档保留与快照策略、快捷恢复快照；断点续传与对端离线等异常交互要
  按常态设计。用户定稿：配置放共享目录；默认快照 24 小时/保留 7 份；安全恢复（只补缺失/覆盖不同，
  不删快照后新增）并在恢复前列完整名单；续传落盘跨重启；离线自动退避并显示「等待对端」。
- 后端：`shares.py` 增加 `archive_days/snapshot_hours/snapshot_keep`；新增 `fileshare/snapshot.py`
  （快照硬链接去重、安全恢复 plan/apply、归档 copy/list/prune、磁盘保护）；协议加 `part` 与破坏性
  操作前的归档回调；`sync.py` 加 `.state/fileshare/xfer/<task>.json` 续传、5/30/120/600 s 退避、
  `state/waiting_reason/next_try/attempts/resume`；`monitor_server.py` 加 `300 s` 快照/清理巡检、
  `/api/fileshare/snapshot`（create/remove/plan/restore）与归档回调接线。
- 前端：共享表单增加归档天数/快照频率/保留份数（可编辑）、卡片徽标、「快照」面板、恢复确认层
  （完整名单 + extra 提示）；同步任务按 waiting/retrying/transferring/paused/error 渲染，waiting 带
  倒计时；只读禁用。
- 测试：`fileshare_snapshot_selftest` 56 PASS；`fileshare_sync_selftest` 71 PASS（含中断续传、校验
  不一致重传、5 次失败转 error、离线 waiting）；`fileshare_selftest` 增加双实例快照恢复与「删除前
  进共享归档」实测；`ui_fileshare_check` 67 PASS；全量回归 security/http/mesh/mesh_discovery/
  service_interface/ui_mesh 全部 PASS。
- 遗留：硬链接去重对「就地修改同一 inode」的快照不严格；快照列举按需遍历，十万级文件共享巡检有
  秒级 stat 开销；退避档位只在内存计数（next_try 持久化），冲突副本改名不续传。

## 2026-11-18 · 1.3.0 打包与双机部署

- 版本：`SERVER_VERSION` / `mozunitor.__version__` / 两个 selftest 横幅升 1.3.0；README 与 AGENTS 同步。
- 构建：PyInstaller onefile 28,542,965 B；隔离 smoke（端口 8599）返回 `version=Mozunitor/1.3.0`。
- 本机：`Mozunitor-prod\Mozunitor.exe` 备份为 `Mozunitor-1.2.0.exe`，替换后由启动脚本拉起；
  `/api/setup/status` = 1.3.0，对端 M1K 为 online / write。
- M1K：停进程 → 备份 `Mozunitor-1.2.0.exe` → scp 新 exe 到临时名 → 覆盖 `Mozunitor.exe` →
  `Start-ScheduledTask Mozunitor`；`/api/setup/status` = 1.3.0，对端 online / write。
- 真机文件共享验证（不是模拟）：本机新建共享 `E2E`（归档 30 天、快照 24h×7）；M1K 经
  `/api/mesh/connect` 认证后 `fileshare=true` 且列出该共享；M1K 建同步任务后，本机写入
  `from-local.txt` → M1K 出现且内容一致；M1K 写入 `from-m1k.txt` → 本机出现；本机对共享
  `POST /api/fileshare/snapshot create` 成功（3 文件 / 66 B）。测试结束已删除任务、共享、目录与挂载。
- 遗留：M1K 的 WebDAV 单文件上限仍是默认 50 MB（未在 M1K 点授权），映射大文件受限；同步与快照
  不走 WebDAV，不受影响。M1K 计划任务会话下盘符在 SSH 会话不可见，实测属预期（盘符属于登录会话）。

## 2026-11-18 · 1.3.1：修复 M1K 内测缺陷报告

- 依据 `M:\Mozunitor-prod\Mozunitor-内测缺陷报告-20261118.md` 逐项处理（M-02 在 1.3.0 已修复，
  旧日志是 1.2.0 的；H-01/M-01/M-06 属部署配置/脚本）。
- H-01：两台 `services.json` 的 `panel.logs[0]` 改到各自部署目录的 `logs\self-update.log`；
  改前各留 `services-1.3.0-backup.json`。
- H-02：exe 内嵌版本资源（`tools/make_version_file.py` → PyInstaller `--version-file`）；
  `app.out` 首行写 `Mozunitor 1.3.1 启动`；`/api/session/launch` 与 `/api/setup/complete`
  补 `version`/`node`，设置页标题显示版本；部署目录加 `VERSION.txt`。
- H-03：后端载入失败除 `app.out` 外写 `security.jsonl` 的 `config_load_failed`；错误窗口注明记录位置。
- M-01：两台 `services.json` 的面板说明由 `0.0.0.0:8090` 改为实际的 `127.0.0.1:8090`。
- M-02：1.3.0 起 `mesh_tunnel_open` 已带 `peer`（`monitor_server.py:5971`），无需改动。
- M-03：`audit.py` 与 `app.py` 统一为 RFC 3339 带冒号偏移（`+08:00`），`app.out` 同步。
- M-04：新增 `identity.harden_dir()`，启动时把 `.state`（及 `MOZU_STATE_DIR`）ACL 收紧到
  当前用户 SID + SYSTEM + Administrators，失败重试 3 次并记录；`harden_file` 也改用 SID 并检查退出码。
- M-05：WebView2 缓存改到 `%LOCALAPPDATA%\Mozunitor\webview`；旧 `.state\webview` 未删，待授权清理。
- M-06：删除 M1K 的 `start-stage.cmd`（含明文 `MOZU_SETUP_CODE`，1.1.4 起已无代码读取），
  内容存档在本地 `temp/m1k-start-stage-removed.cmd`。
- N-01：部署目录保留 `Mozunitor-<版本>.exe` 与 `VERSION.txt`，回滚方式写进 README。
- N-02：`app.out` 超过 4 MB 轮转为 `app.out.1`。
- 部署与实测：1.3.1 构建后本机与 M1K 都替换并重启；`/api/setup/status`、`Server` 头、exe 属性、
  `app.out` 首行、设置页标题均为 1.3.1；两台 `.state` ACL 只剩当前用户/SYSTEM/Administrators；
  `security.jsonl` 新记录为 `+08:00`；M1K 面板说明与自更新日志路径已修正；故障注入验证
  `config_load_failed` 落盘。全量测试 11 个脚本 exit 0（ui_fileshare 68 PASS）。
- 遗留：旧 `.state\webview` 缓存（本机与 M1K 各约 71 MB）未删；M1K 的 WebDAV 单文件上限仍为
  默认 50 MB；N-03（Server 头含版本）与 N-04（旧清单并存）按接受处理，未改。

## 2026-11-18 · 1.3.2：大目录同步 + 本机 ↔ M1K 的 Sync 同步

- 背景：要把本机 `Desktop\Sync`（约 3.2 万文件 / 7.5 GB）与 M1K `***REMOVED***`（约 12.2 万文件 / 23.8 GB）
  双向同步；原引擎清单 2 万条截断、每轮全量传清单、首同步逐文件哈希，都撑不住。
- 引擎：协议新增 `manifest_sig` + `manifest_page`（服务端 30 s 递归快照缓存、共享级 epoch 失效、
  页默认 2000/上限 2 万、`MAX_HEADER` 提到 8 MiB）；同步任务每轮先比对签名，变了才分页拉全；
  本地扫描改 `os.scandir` 只收元数据；懒哈希（prev 为空且 size+mtime 相同直接 adopt，size 相同
  mtime 不同才两侧各算一次；变化侧才哈希；传输顺流算 hash 回写 base）；任务间隔按规模自适应
  （≤5000 文件 5 s、≤5 万 30 s、更大 60 s）。测试 91 PASS（含 25000 文件目录、分页、reset、懒哈希）。
- 部署：1.3.2 已替换本机与 M1K，旧版 `Mozunitor-1.3.1.exe` 备份；两机 `VERSION.txt` = 1.3.2。
- 同步配置：本机共享 `Sync`（id 2fc61c，write，归档 30 天，快照关闭）；M1K 任务 `Sync`
  （id 961154，`***REMOVED***` ↔ 该共享，mode both）。
- 首轮同步进行中：计划 141,163 个动作（含 1.2 万同 size 不同 mtime 的惰性哈希比较），启动后约 7 分钟
  完成 2,532 个、1.54 GB，速度约 6 MB/s；M1K E: 剩余 21.1 GB，本机 C: 剩余 441.7 GB。
  预分析：仅本机有的文件 19,175 个 / 3.34 GB（推给 M1K），仅 M1K 有的 108,878 个 / 19.26 GB
  （拉到本机），size 不同冲突 58 个，size 相同待比较 12,361 个（上限 2.08 GB 冲突副本）。
- 后续：等首轮收敛后抽检两侧文件、统计冲突副本与剩余空间；再决定是否需要并行传输优化
  （当前串行约 6 文件/s，首轮预计数小时）。

## 2026-11-18 · 1.3.3：大目录同步的隧道重认证

- 现象：并行 23 个同步任务时，长任务偶发 `MeshError: HTTP 401` 卡在扫描阶段。根因是
  `_fileshare_client` 的隧道重连复用创建时捕获的 `mozm_` token；任务跨过 600 s 会话 TTL
  后重连被对端 401。
- 修复：`_mesh_auth(peer, force=True)` 支持强制刷新；隧道 opener 遇 401/403 时清掉该 peer
  的 token 缓存并重认证后重试一次。1.3.3 已部署两台。
- 同步进度（03:10）：23 个按目录拆分的任务并行跑了约 40 分钟，`handmaid` 拉取 2.06 GB、
  `webmai` 0.86 GB、`adx-charts` 8.6 GB 已推完；M1K E: 剩余 18.9 GB，本机 C: 剩余 430 GB；
  仅 `RapidRAW` 保留重启前的旧 401 错误，正在传输中。

## 2026-11-18 · 1.3.4：Resilio 冲突与 .sync 排除

- 首次合并完成后发现 M1K 的 **Resilio Sync 一直在运行并管理 `***REMOVED***`**（`.sync` 元数据、进程 20008），
  两套同步器同时写同一目录，`.sync` 里出现我们产生的 `FolderType.conflict-…` / `ID.conflict-…`。
- 处理：停掉 M1K 的 Resilio 进程并移除其 HKCU 自启动项（`HKCU\...\Run\Resilio Sync`，原值已记录）；
  删除两侧 `.sync` 里由本次同步产生的冲突副本；引擎从 1.3.4 起跳过 `.sync` 元数据目录
  （协议快照与本地扫描都跳过），避免再次把 Resilio 状态同步给对端。
- 1.3.4 已部署两台（旧版 `Mozunitor-1.3.3.exe` 备份）；23 个按目录任务恢复并全部 idle，errors=0。
- 最终收敛：本机 141,206 / M1K 141,230 个文件，**仅一侧存在的只有 24 个**，全部位于符号链接/Junction
  之下（`RapidRAW` 的 DirectML.dll 符号链接、`webmai/.pnpm-store` 与 `.dsh/skills` 的 Junction），
  引擎按设计跳过；两侧同名文件大小差异 0。
- 冲突副本：两侧各 60 个、集合一致（去掉 `.sync` 的 2 个后），旧版本保留、无静默覆盖。
- 磁盘：M1K `E:` 剩余 18.6 GB，本机 `C:` 剩余 421 GB；Resilio 进程已不在运行。

## 2026-11-18 · 1.3.5：冲突副本查看器

- 背景：首轮合并产生 60 个 `*.conflict-*` 副本，逐个在资源管理器里对比不直观。
- 后端：新增 `GET /api/fileshare/conflicts`（扫描本机共享与同步任务的本地目录，列出冲突副本与
  当前文件的大小/时间/类型）与 `GET /api/fileshare/conflict`（按需生成 unified diff）；文本单行截断
  600 字、总量 64 KB、400 行，二进制或超过 2 MB 只给说明；`.sync` 元数据目录不扫描。
- 前端：文件共享窗口新增「冲突副本」按钮与面板；点一行显示「冲突副本 vs 当前文件」的差异，只读
  会话也能查看。
- 测试：`fileshare_selftest` 增加列表/文本 diff/二进制/`.sync` 排除断言；`ui_fileshare_check` 70 PASS。
- 实测：本机与 M1K 各列出 60 个冲突（Majproject 57、Majdata 2、Workspace 1）；示例差异为
  `.index.json` 中的绝对路径不同。
- 环境：用户已卸载 Resilio Sync；旧 WebView 缓存已清理（本机 71.6 MB、M1K 71.4 MB）；
  M1K 的 `RapidRAW`、`VisualMaj` 两个同步任务由用户删除，不再同步；其余 21 个任务 enabled、
  idle、errors=0。
- 版本 1.3.5 已部署两台，旧版 `Mozunitor-1.3.4.exe` 备份。

## 2026-11-18 · 1.3.6：冲突列表布局修正

- 现象：1.3.5 的冲突列表在真实面板里行高被全局 `button { height:30px; white-space:nowrap;
  justify-content:center }` 压住，文件名与元信息重叠。
- 修复：`.fs-conflict-row` 改为 `height:auto; min-height:40px; align-items:flex-start;
  justify-content:flex-start; white-space:normal`，去掉 `button::before` 箭头，名称/元信息改为整行块级；
  UI 测试截图确认列表与 diff 正常。
- 1.3.6 已部署两台（旧版 `Mozunitor-1.3.5.exe` 备份），冲突列表仍为各 60 个，21 个同步任务 idle、errors=0。

## 2026-11-18 · 冲突清理与目录整理

- 按「以本机文件为准」：把本机 Sync 里的 60 个冲突副本移到
  `Mozunitor-prod\conflict-backup\20261118-134238\`（附 manifest.json），同步已删除 M1K 对应副本；
  两侧冲突列表均为 0。
- 删除本机 `RapidRAW`（51,939 文件 / 4,771 MB）与 `VisualMaj`（13,635 文件 / 1,461 MB），M1K 已无这两个目录。
- M1K 的 MiaCode 目录改名为 `MiaCode_2.0.1_win_x64`：同步任务改到新目录名并补建共享侧目录，
  734 个文件已一致；旧 `MiaCode-v1.2.0-win64-f7600e36` 本机保留（1,685 文件），M1K 只剩空目录。
- 最终：本机 76,306 / M1K 74,642 个文件；仅本机存在 1,685（旧 MiaCode 目录，预期），
  仅 M1K 存在 21（webmai 的 Junction/符号链接，按设计跳过），同名文件大小差异 0。
- 21 个同步任务 enabled、idle、errors=0；本机 `C:` 剩余 427 GB，M1K `E:` 剩余 18.6 GB。

## 2026-11-18 · 1.3.7：终止可验证 + 节点命名

- 缺陷报告 `MZ-20261118-S0KILL`（M1K 侧）：ollama / RAG / ollama-proxy 跑在 Session 0，面板终止拿
  `Access is denied`，但 restart 仍执行幂等脚本并按端口就绪返回成功，属于假成功。
- 修复：kill 脚本逐个 PID 报告 `killed` / `denied(原因)`；restart 在 kill 后端口仍监听时直接返回
  `ok=false` 并给出失败步骤，不再执行启动脚本。实测 M1K `ollama` 重启：`ok=False`，步骤显示
  `denied 31608`，PID 31608 未变化。
- 节点命名：本机 `node` 由 `m1kbox-pc / 本机` 改为 `m1kbox`；M1K 节点名由 `M1zukiri` 改为
  `m1zukiri`；清理 M1K 侧旧 `m1kbox-pc` 的 peers/nodes 记录，`peers.list` 改为 `m1kbox`。
  两侧设备栏现在分别是「本机 m1zukiri / m1kbox」与「本机 m1kbox / m1zukiri」。
- 1.3.7 已部署两台（旧 `Mozunitor-1.3.6.exe` 备份）；报告建议的「管理员身份或改用户会话托管」才能
  真正重启 Session 0 进程，未代替管理员改计划任务。

## 2026-11-18 · 1.3.8：设置页提权

- 设置新增「权限」：显示当前权限；「以管理员身份重启」用 `ShellExecuteW("runas")` 发起 UAC，
  新实例带 `--elevated-start --takeover-pid <旧 pid>` 等待旧进程退出后接管；「启动时提权」偏好存
  `.state/app-prefs.json`，下次启动自动弹 UAC（UAC 被拒则继续以标准权限启动）。
- 终止/重启失败若判定为权限拒绝，动作结果带 `needs_elevation=true`，前端结果条与 toast 直接提示
  去 设置 → 权限 提权。
- 接口：`GET /api/elevation` 读状态；`POST /api/elevation` 保存 `elevate_on_start` 或请求
  `elevate_now`（仅本机管理员；测试用 `MOZU_NO_ELEVATE=1` 返回 409）。
- 验证：两台 GET/POST 提权状态与偏好均通；M1K `ollama` 重启返回 `ok=False needs_elevation=True`；
  `security_http_selftest`、`ui_fileshare_check` 73 PASS。
- 1.3.8 已部署两台（旧 `Mozunitor-1.3.7.exe` 备份）；真实 UAC 交互留人工验收。

## 2026-11-18 · 1.3.9：设备块默认展开

- 机器块顺序保持「本机在前、对端按 id 排序」；默认改为**本机各层级展开、对端折叠**
  （核心异常不再强制展开，异常仍由顶部横幅与分组计数提示）。
- 折叠偏好键升到 `mozunitor.collapse.v2`，升级后旧的手工折叠状态不生效，统一按新默认展示。
- 验证：`ui_mesh_check` 增加「本机块默认展开」断言；`ui_fileshare_check` 73 PASS。
- 1.3.9 部署两台（旧 `Mozunitor-1.3.8.exe` 备份）。M1K 侧用户已以管理员身份运行并开启
  「启动时提权」（`/api/elevation` 返回 admin=true、elevate_on_start=true），提权链路实测可用。

## 2026-11-18 · 1.3.10：P1 日志治理 + P2 预检/提权入口

- P1（M1K 侧）：`D:\LLMdeploy\ollama-proxy.py` 不再记录 `/api/tags`、`/v1/models` 轮询访问日志；
  ollama / proxy 改由 `D:\LLMdeploy\logwrap.py` 启动，`ollama-serve.log`、`proxy.log` 按 10 MB × 保留 3 份
  轮转；`m1k-services.ps1` 同步修改（更新前备份 `*.bak-20261118-150321`）。
- 部署中 `m1k-services.ps1` 首次替换版有引号错误，导致脚本无法执行、服务一度全部停止；修正后经面板
  重启 ollama / proxy / rag 全部恢复（ollama/proxy 由 logwrap 拉起，rag 正常监听 8000）。
- P2（面板）：`/api/state` 每项新增 `terminate` 预检（按 `kill_port` 属主 PID 试 `PROCESS_TERMINATE`）；
  不可终止时前端置灰终止/重启并显示「去提权」按钮，失败结果条也可直接打开 设置 → 权限。
- restart 判定改为只看 kill 是否明确 `denied`：避免看护进程重新占端口被误判失败；拒绝时仍不执行启动脚本。
- 验证：`security_http_selftest`、`service_interface_selftest`、`ui_mesh_check`、`ui_fileshare_check` 全部通过；
  M1K 上 ollama/proxy 已由 logwrap 托管，proxy 轮询日志不再增长。

### 1.3.10 部署验证（15:1x）

- 两台均已升到 1.3.10。M1K `/api/state` 中 ollama / ollama-proxy / rag 的 `terminate` 预检均为
  `ok=true`（面板当前管理员），三服务进程与端口正常；同步任务 21 个、idle、errors=0。
- ollama / proxy 已由 `logwrap.py` 托管（父进程 python → 子进程 ollama/proxy）；代理访问日志不再
  新增 `/api/tags`、`/v1/models` 行（实测请求前后文件大小不变），普通请求（如 `/api/ps`）仍记录。
- 轮转阈值 10 MB × 保留 3 份；当前日志未达阈值，轮转逻辑已用本地小阈值用例验证。
- 过程中的插曲：首次替换 `m1k-services.ps1` 时引号写错，导致启动脚本语法失败、服务一度停止；
  修正后经面板重启 ollama/proxy/rag 全部恢复，备份文件为 `*.bak-20261118-150321`。

### 15:12 修复提权后重启弹出常驻命令行窗口

- 原因：logwrap 由 `cmd.exe /c` 启动，cmd 会一直等待包装器（及其 ollama/proxy 子进程）退出，
  控制台窗口随之常驻。
- 修复：`m1k-services.ps1` 改为直接用 `pythonw.exe` 启动 `logwrap.py`（无控制台）；`logwrap.py`
  增加 `--env K=V` 传参并用 `CREATE_NO_WINDOW` 启动子进程，ollama/proxy 不再经过 cmd。
- 验证：进程树为 WMI → pythonw(logwrap) → ollama / proxy，无 cmd/powershell 残留；11434/11435
  正常监听，日志继续写入（ollama 231 KB / proxy 28 KB）。

## 2026-11-18 · 1.3.11：按名清理限定路径（远端 P0-3）

- 问题（M1K 实测）：`ollama.stop.kill_first` 为 `["llama-server", "ollama app"]`，按名匹配会连
  Bonsai 的 runner 一起杀掉（两个进程都叫 `llama-server.exe`，路径分别是
  `...\Programs\Ollama\lib\ollama\` 与 `D:\LLMdeploy\bonsai2\bin\`）。Bonsai 驻留时终止 ollama
  会连带卸掉它的模型。
- 修复：`kill_first` / `kill_first_remote` 的每项可写成 `{"name": ..., "path_contains": ...}`；
  字符串形式保持不变（仅按名）。带路径的项在 PowerShell 侧按 `Path` 子串（不区分大小写）筛选，
  路径读不到的进程不终止，结果里单独报 `path unreadable`。契约 `kill_process.names` 同步接受对象。
- 内存统计（`freed_mb`）与「先杀」展示行也按同一规则过滤/格式化。
- 验证：`service_interface_selftest` 新增三条纯契约断言与一条端到端断言（两个同名同用途的
  `cmd.exe` 拷贝，只终止路径匹配的那个）；另用生成片段在本机实跑，确认路径不匹配的进程存活。
- 剩余边界：预检（`terminate`）仍只看 `kill_port` 属主 PID，按名清理的进程不参与预检。

### 1.3.11 部署验证（17:24 / 17:45）

- 本机：IPC 干净退出 → 换 exe（旧版存为 `Mozunitor-1.3.10.exe`）→ explorer 拉起；响应头
  `Mozunitor/1.3.11`、托盘与 IPC 正常，17 个条目里 13 个在线（4 个未运行的是临时工具与代理）。
- M1K：新 exe 与 services.json 先上传暂存，两台 SHA256 一致；用计划任务重启，面板按
  「启动时提权」走 UAC 接管（`logs\app.out` 可见发起 UAC → 管理员实例 → 托盘已起），
  新进程 pid 30692、Session 1、`/api/elevation` admin=true。
- M1K 配置：仅把 ollama `stop.kill_first` 的 `llama-server` 改成
  `{"name": "llama-server", "path_contains": "\\Ollama\\lib\\ollama\\"}`（`ollama app` 仍按名）；
  换配置前备份 `services.json.bak-20261118-174454`，13 个服务全部通过契约校验。
- 重启面板把 rag 一起带走了：它由 `m1k-services.ps1` 经 `Start-Process` 拉起，仍在面板 Job 里；
  经面板 `/api/restart` 重新拉起后 8000 恢复。ollama（23980）与 proxy（23632）由 WMI/logwrap
  托管，pid 未变。
- 结果：M1K core+normal 7/7 在线、13 个条目；同步任务 21 个、errors=0；ollama 终止预检 `ok=true`。
- 未执行的真实验收：bonsai 模型驻留时终止 ollama、确认其 runner 存活 —— 当前 bonsai 未预热
  （无 `llama-server` 进程），预热要占 11.9 GB 显存，留到下次驻留时做。
- 顺带：本机对 m1zukiri 的旧节点记录已失效（`/api/node` 返回 401 且不回落 mesh），清掉后经账号
  挑战应答恢复在线、节点名正确；这是旧配对记录与新面板不匹配，与本次改动无关。

## 2026-11-24 · 1.3.12：托盘只认双击，启动不再抢前台

- 现象（本机）：面板时不时自己出现在当前应用最上层。查 `logs\app.out` 的 15 条「窗口已显示并置前」
  发现四组同秒两条（11-16 13:34:10、20:11:46，11-17 18:53:15，11-21 22:29:00），其余为单条。
- 原因一：`MenuItem(..., default=True)` 在 pystray 0.19.5 的 win32 后端由 `WM_LBUTTONUP` 触发
  （`_win32.py:200`），单击即弹窗；双击产生两次 UP，于是连弹两次。托盘历史上所有弹窗都来自这里
  （这些记录前没有「启动」行，不是第二实例）。
- 原因二：`webview.start(func=focus_window)` 在每次启动后 `SW_RESTORE` + 临时 `HWND_TOPMOST` +
  `SetForegroundWindow`，开机自启（`Startup\Mozunitor.lnk` → `start-mozunitor.cmd` → exe）每次都抢前台。
- 原因三：任何第二次启动都会经 IPC 让已有实例 `show`，不区分人点开的与被保活/计划任务拉起的。
- 修复：`app.tray_double_click()` 吞掉单击、两次 UP 在 `GetDoubleClickTime()` 内才显示；右键菜单
  「打开面板」照旧；`--background` 建隐藏窗口且不置前，重复的后台启动只 `ping`；「设置 → 启动」新增
  「开机时启动 / 后台启动」，快捷方式由 `mozunitor/startup.py` 写（`/api/startup`，write + 本机 + CSRF）。
- 验证：`app_shell_selftest`（单击不显示 / 双击一次 / 右键透传 / `--background` 解析）、
  `security_selftest` 与 `security_http_selftest` 全 PASS；另起隔离实例（8199 端口、独立 mutex 与 state）
  实测 `--background` 后主窗口 `IsWindowVisible=false`、IPC `show` 后为 true、`quit` 正常退出。

## 2026-11-25 · 1.3.12 部署到 M1K，计划任务改为最高权限

- 现象（M1K）：面板同样会自己到前台。`***REMOVED***\logs\app.out` 里 11-25 00:09:04 与 20:20:56
  都是「Mozunitor 1.3.11 启动」→「已有实例在跑，已请求它显示窗口」→「窗口已显示并置前」，
  即保活调 `schtasks /run` 时旧代码把已有窗口拉到前台。
- 部署：本机 1.3.12 exe（`E4BDE7…3D59`，28605642 字节）上传到 `***REMOVED***`，旧实例经 IPC `quit`
  停掉，`Mozunitor.exe` 改名 `Mozunitor-1.3.11.exe`，新包换名就位；`start-mozunitor.cmd` 的 start 行加
  `--background`。
- 提权：M1K 的 `.state/app-prefs.json` 开着「启动时提权」，计划任务原本是 LeastPrivilege，所以每次开机与
  保活都弹 UAC（11-22 至 11-24 共 6 条记录）。改为 `RunLevel=HighestAvailable` 后开机即以管理员身份运行，
  不再「已发起 UAC → 当前进程退出 → 提权接管」。
  - `schtasks /change /tn Mozunitor /rl HIGHEST` 在这台机器上会让 ssh 会话挂死（60 s 无返回），改用 XML：
    `/query /xml ONE` 导出 → 在 `</UserId>` 后插 `<RunLevel>HighestAvailable</RunLevel>` →
    `/create /xml ... /f`。
- 验证：`schtasks /run` 后日志为「1.3.12 启动 / IPC 就绪 127.0.0.1:55996 / 托盘已起」，无提权行；
  `/api/elevation` admin=true；主进程 `MainWindowHandle=0`。再跑一次任务只多「已有实例在跑；本次是后台启动，
  不唤起它的窗口」，pid 不变、无「窗口已显示并置前」。
- 连带：换 exe 前停旧实例只停面板，`m1k-services.ps1` 拉起的 rag 早在 11-24 14:10:35 就随上次面板提权重启
  收到 `^C` 退出（`rag.err.log` 只有 2 字节 `^C`），到今晚仍未恢复；经 WMI 跑 `m1k-services.ps1`（按端口幂等）
  拉回，`***REMOVED***:8000` 起来后 `/health` 5/5；`llm-console` 也在重启后掉线，用 `/api/restart` 拉回。
- 遗留差异：M1K 的自启是计划任务，设置页的「开机时启动 / 后台启动」只写启动目录快捷方式，管不到它。
## 2026-11-25 · 文件共享：M1K 从未声明共享目录，同步任务改名后失配

- 现象（M1K）：`.state\fileshare\sync.json` 的 21 个任务全部 `state=waiting`、`waiting_reason=设备不在节点列表中`，
  `last_ok` 停在 2026-11-18 14:19:06；本机面板文件共享页把 M1K 标成「不支持（1.2 旧节点，只放行服务隧道）」。
- 原因一（同步停摆）：11-18 14:16–14:19 的手工脚本（`***REMOVED***\logs\fix_node*.py`）把节点 id 从
  `m1kbox-pc` 改成 `m1kbox`，但没改 `sync.json` 里 21 个任务的 `peer_id`。`SyncEngine._peer`（sync.py:573）
  按 `row["id"] == peer_id` 匹配取不到，`_execute`（sync.py:461）于是每次 `_wait_task(..., "设备不在节点列表中")`
  （sync.py:478-480），任务调度照跑、传输永不发生。
- 原因二（显示「不支持」）：M1K 的 `.state\fileshare\` 从来没有 `shares.json`，`FILESHARE_STORE.has_enabled()`
  为假，`_handle_fileshare_tunnel` 回 404「本节点没有开放文件共享」（monitor_server.py:6282-6284）；本机探测把该 404
  映射成 `fileshare=false`（monitor_server.py:3760 起），`fileshare.js:256` 据此走「1.2 旧节点」分支（:269）。
  与版本无关：两侧都已是 1.3.12，35 个模块里只有 `prefs`、`security.authz` 两处字节码不同。
- 修复一：经 IPC `quit` 停 M1K 实例（第一次 quit 后 4 s 被外部拉起，需轮询确认进程消失再改文件，否则 10 分钟一次的
  SyncStore tick 会写回）后，把 21 个任务合并成 1 个整树任务（local `***REMOVED***`、remote 取共享根、`peer_id=m1kbox`），
  21 份基线按 `remote_path` 前缀合并进新基线 `sync\b1e7c4.json`（74620 条），计数、字节、冲突数按任务累加；旧
  `sync.json`、`sync\`、`xfer\` 整体备份在 `logs\fileshare-fix-20261125-210132\`。
- 修复二：M1K 上用 `X-Mozunitor-Local-Token`（`.state\local-token`）对 `http://127.0.0.1:8090/api/fileshare/share`
  发 `op=add`，新增共享 `Sync → ***REMOVED***`（读写、archive 30 天）。ShareStore 内存与磁盘同时更新，不重启、不中断传输。
- 验证：M1K 任务 21:05:19 `scanning` → 21:06:27 `transferring`、`error` 空；两侧各触碰约 60 个文件、各 3 个
  `.conflict-*`（均在 `Majproject\制作中\Purarine\.miacode\`，无冲突风暴）；`moz_probe.py` 得 `fileshare:1` 与
  `shares=[5a0b42 Sync write]`；本机 `/api/fileshare/state` 里 M1K `fileshare=true`；WebDAV
  `/r/<token>/M1K/Sync/` 由 502 转 207（peer 段用显示名，不用节点 id）。
- 连带：查 WebDAV 时发现 `_CODE_STATUS` 没有 E_SHARE 的映射，缺共享时报 502 而不是 404/409（webdav.py），暂未改。
- 遗留：`fileshare.js:269` 把「对端没开放共享」和「旧节点不支持」写成同一句，需分状态；首次整树传输按实测
  1.08 MB/s 估需 1–2 小时；合并后的 21 份旧基线与 `xfer\` 碎片未清理。
## 2026-11-25 · 1.3.13：文件共享页把「没声明共享」与「旧节点不支持」分开

- 现象：面板「设备与共享」把 M1K 标成「不支持（1.2 旧节点，只放行服务隧道）」，实际是 M1K 没有声明任何共享目录。
- 原因：`_fileshare_probe_peer`（monitor_server.py:3760）把隧道 404 一律记成 `fileshare=false`，前端
  `fileshare.js:269` 只有一种文案。而 404 有两个来源——`_handle_fileshare_tunnel` 的「本节点没有开放文件共享」
  （新节点、没声明共享）与 `_handle_mesh_tunnel` 未知服务分支的「没有这个可暴露服务」（1.2 及更早版本）。
- 修复：探测结果增加 `reason`（`no-share` / `old-node`，随 `/api/fileshare/state` 的 peers 下发）；前端新增
  `peerWhy()` 按 reason 分成两种说明，徽章分「无共享」「不支持」，老后端不下发 reason 时给中性文案，不猜版本。
- 验证：mock `_fileshare_client` 抛 404 两条文案 → `old-node` / `no-share`，抛 502 → `fileshare=true`；
  `fileshare_selftest`、`fileshare_webdav_selftest`、`fileshare_sync_selftest`、`fileshare_snapshot_selftest`、
  `security_selftest`、`security_http_selftest`、`mesh_selftest`、`mesh_discovery_selftest`、
  `service_interface_selftest` 全 exit 0；`ui_fileshare_check.py` 73 PASS / 0 FAIL。
- 部署：本机 `Mozunitor-prod` 与 M1K `***REMOVED***` 均换 1.3.13（旧包改名 `Mozunitor-1.3.12.exe`），
  经 IPC `quit` 停止后替换、`start-mozunitor.cmd` / 计划任务 `\Mozunitor` 启动；两侧 `/api/setup/status`
  均报 `Mozunitor/1.3.13`，M1K 同步任务 `b1e7c4` 重启后重新进入 `scanning`。
- 连带：`VERSION.txt` 此前停在 1.3.11，本次随包写 1.3.13。
- 遗留：`fileshare/webdav.py` 的 `_CODE_STATUS` 仍没有 E_SHARE 的映射，对端缺共享时列目录回 502 而不是 404/409。

## 2026-11-26 · 历史脱敏并推到公开仓库

- 现象：`feat/1.2-mesh` 累积 104 个 commit（1.2.0 → 1.3.13）从未推送，本地 tag 停在 `v1.1.5`；远端只有 1.1.x 的 `main`。
- 原因：仓库自 1.1.x 起就是公开的，而历史提交里带着真实 tailnet 地址、自签证书指纹、一次性 setup code、
  私人邮箱与构建产物的绝对路径。
- 修复：用 `git filter-repo` 重写全部历史——替换真实地址与证书指纹、邮箱统一为 noreply、删掉
  `mobile/.dart_tool`、`mobile/build`、`local.properties` 等构建产物；再 force push `main`、
  `refactor/security`、`feat/1.2-mesh` 与 8 个 tag。
- 验证：重写后 `--all` 共 104 commit、8 tag；对真实地址、用户名路径、校园标识、setup code、带冒号指纹、
  私人邮箱的全历史检索均 0 命中；远端 clone 复核与本地一致。
- 连带：重写前全库备份在 `%TEMP%\Mozunitor-pre-scrub.bundle`（14 MB），需要旧历史时用
  `git bundle unbundle` 取回。
- 遗留：GitHub 对曾被访问过的旧 commit 仍能解析，彻底清除要联系 GitHub Support；`main` 仍停在 1.1.x，
  当前版本 1.3.13 在 `feat/1.2-mesh`。
## 2026-11-28 · 1.3.14：删掉 1.1 的 SSH 中继与远端采集通道，跨机可见性归 mesh

- 现象：本机面板常驻 5 个 `relay-*` 服务（`relay-ollama`/`relay-proxy`/`relay-rag`/`relay-dsh`/`relay-panel`）、
  一个 `remote` 组与一个探 M1K Ollama 的 `llm-endpoint`；`/api/state` 的 `remote_meta` 每 30 秒刷一条
  `ssh: Could not resolve hostname peer: 不知道这样的主机。（已连续 380 轮）`；`relay-rag`、`relay-dsh`
  长期红（对端 28000/29387 接了就断），`dsh` 恒红但进程在跑。
- 原因：1.1 的服务暴露靠本机 `ssh -L` 隧道 + `collect_remote.ps1` 远端采样，1.2 的 mesh 上线后两条通道都没删——
  面板于是绕开 mesh 鉴权去探对端服务、按本地转发端口判对端死活；`REMOTE_HOST` 还停在 `"peer"` 占位符，
  每次采样必然失败。判断依据是面板的分工：本机把本地服务注册进来，mesh 负责配对、暴露与引入对端服务；
  注册一个「直接探远端」的服务等于把 mesh 的活抢过来。`dsh` 恒红则是探针过期：写死 `127.0.0.1:11506`，
  而 DSH 的回环端口每次启动都变。
- 修复（`monitor_server.py` 7503 → 7016 行）：删 relay 子系统（`_relay_pipe`/`_relay_handle`/`_relay_listener`/
  `relay_start_listeners`/`relay_status`/`build_relay_services`、视图 `relay` 字段、保活对 relay 的判活、
  设置页跳过、`_rag_base` 的中继优先、`main()` 的启动调用）；删远端采集通道（`REMOTE_HOST` 与 4 个 `REMOTE_*`
  常量、`sample_remote_loop`、`State.remote`/`set_remote`/`remote_failed`、`pid_of`/`pids_of`/`pid_of_name`/
  `proc_info` 的 `where` 分支、`remote-port` 探针、`kill_remote_port`/`wait_remote_port`/`wait_remote_process`/
  `start_remote`、`_read_log_tail` 的 `D:` 分支、`tools/collect_remote.ps1`）；`ssh_inline` 改成必须显式传 `host`，
  只剩 mesh 拉起对端面板一处用。契约同步：`PROBE_KINDS` 去掉 `remote-port`，`probe.where` 只接受 `local`，
  schema 同步；`restart.kill_first` 写进 `_restart_from_class` 与文档。
- 服务清单：`dsh` 改成进程探针（`name` 取 `Get-Process` 的 `ProcessName`，不带扩展名；`cmd` 用 `dsh-desktop-host`
  把主进程从 13 个同名 Electron 进程里挑出来），重启用 `kill_first` + `wait_process`，`ops.open` 删掉；
  `llm-endpoint` 与 `forwards.ports` 里的 `relay-dsh` 一并删。
- 自更新检查：`tools/ops/panel/update-status.ps1` 在找不到 `$root\tools\update.py` 时 `exit 1` 并说明
  「exe 部署只有解包目录里带 tools\update.py」，不再静默 exit 0 让面板显示一份空计划。
- 验证：`security_selftest`、`security_http_selftest`、`mesh_selftest`、`mesh_discovery_selftest`、
  `service_interface_selftest`、`app_shell_selftest`、`device_channel_selftest`、`device_sync_api_selftest`、
  `fileshare_selftest`、`ui_mesh_check` 全 exit 0，`ui_fileshare_check.py` 73 PASS / 0 FAIL。
  部署后 `/api/state` 里 `relay`/`remote_meta` 字段消失、11 项服务里 `dsh` 转为 `up`（`进程存在（命令行含 dsh-desktop-host）`）、
  `POST /api/op?id=panel&op=status` 返回 `ok=false, exit_code=1` 并带两条 warn；mesh 侧 `m1zukiri` 仍 `online`
  （latency 67.7 ms），隧道 `panel → 8091` 仍 `listening`。
- 部署：本机 `Mozunitor-prod` 换 1.3.14（28786276 字节，SHA256 `9AB663034507E00102AD5DE3EDF1FFF071CA94920EBEF942851049B1255156E3`），
  旧包改名 `Mozunitor-1.3.13.exe` 留作回滚点，`VERSION.txt` 写 1.3.14；经 IPC `quit` 停实例后
  `start-mozunitor.cmd --background` 拉起。手工清掉 5 个残留的 `ssh -L` 中继进程（11434/11435/8000/19387/18090）
  与 1 个卡住的 `ssh peer` 采集进程，端口全部释放。M1K `***REMOVED***` 换同一个包（同 SHA256，
  旧包改名 `Mozunitor-1.3.13.exe`），`services.json` 删 `relay`（4 个 listener 21434/21435/28000/29387）与
  `intervals.sample_remote_ms`，备份留 `services.json.bak-20261128-2347`；经 IPC `quit` 停实例后
  `schtasks /run /tn Mozunitor` 拉起，四个 listener 端口随即释放，`/api/setup/status` 报 `Mozunitor/1.3.14`。
- 连带：`AGENTS.md` §4 里的 `tools\ui_fileshare_selftest.py` 从来不存在（真实脚本是 `ui_fileshare_check.py`），
  本次改掉；`monitor_server.py` 里 `STATE.pids_of("local", port, host)` 的三参调用（签名早已是两参，
  `py_compile` 查不出来）一并修；9 个自检脚本夹具里的 `sample_remote_ms` 一并删。
- 遗留：M1K 上 `llm-console`（38120）、`dsh`（3081）、`clash`（7897）与 rag（8000）在换包前就没有进程，
  换包后仍 `down`——是 M1K 本机服务没启动，按设计由它自己的面板监控与拉起，本机不再代看。
  `peers` 证书指纹 `9D2F4203…5104AC9` 与 mesh 隧道 `panel → 8091` 不受影响。

## 2026-11-29 · 1.3.15：远端删除不再被同步推回（删除记忆 + 排除规则）

- 现象：在远端清掉 `论文/temp` 等目录后，同步仍不断把本机副本推回远端。本机 `Sync` 目录
  148,174 文件 / 60.8 GB，base 只有 68,784 条，`论文` 下 77,788 个文件从未同步成功过；
  M1K `5a0b42` 归档里 11-28 有 45,884 条删除，但这些记录只在共享端，同步端看不到。
- 根因：base 是唯一的「这文件以前存在过」记忆；`_plan` 对「本地有、远端无、base 无」一律
  `push`，无法区分远端删除与本机新文件。远端删除落进共享归档，却没提供查询接口。
- A 删除记忆：协议新增 `tombstones`（`share, since, cursor, limit`），读共享归档索引、
  同路径取最近一次，20 s 缓存；`_archive_safe` 写完归档立即 `_invalidate_tombstones`。
  同步端每轮 `since` 增量分页拉取，只对「远端不存在且 base 无记录」的路径使用：本地
  mtime 不晚于删除时间且 size 相同 → 本地归档后删除，否则 push 并记一次 conflict。
  手机端 `DeviceFileshareClient.tombstones` 直接抛 `E_OP`，引擎记 unsupported 后不再查。
- B 排除规则：任务字段 `ignore`（`fnmatch` 通配、每行一条、上限 200 条），扫描与计划两处
  生效，命中目录整棵剪枝；`/api/fileshare/sync` 的 add/update 接受 `ignore`，同步任务行加
  「排除」按钮与编辑表单，新增任务表单也可直接填。
- 验证：`security_selftest`、`security_http_selftest`、`mesh_selftest`、`mesh_discovery_selftest`、
  `service_interface_selftest`、`app_shell_selftest`、`fileshare_selftest`、`fileshare_webdav_selftest`、
  `fileshare_snapshot_selftest`、`device_channel_selftest` 全部 exit 0；`fileshare_sync_selftest`
  **97 PASS / 0 FAIL**（新增 4b 排除、4c 墓碑两例）；`ui_fileshare_check` **73 PASS / 0 FAIL**。
- 版本与文档：`mozunitor/__init__.py`、`monitor_server.py` 的 `SERVER_VERSION`、三个 selftest 横幅
  升到 1.3.15；`docs/SPEC-FILESHARE.md` §2/§7、`README.md`、`AGENTS.md` 同轮更新。随后在本机与
  M1K 部署 1.3.15，见下条。
- 坑：墓碑缓存 20 s 内看不到新归档，首轮 4c 因此失败；调试用真实 `FileshareClient.delete` 走
  「删除→归档→失效」全链路，别在测试里直接 `snapshot.archive_copy` 绕过回调。

## 2026-11-29 · 1.3.15 打包与双机部署

- 打包：`python tools\make_icon.py --ico temp\mozunitor.ico`、`python tools\make_version_file.py
  temp\mozunitor_version.txt`、PyInstaller 6.22.3 的 `--onefile --windowed` 命令；`dist\Mozunitor.exe`
  28,794,769 字节，SHA256 `DD71358073CA135588B4DD8D96CBFB00D0B937A7CE006E1582C62CE494F1D72F`。
- 本机：IPC `quit` 停旧实例，旧包留 `Mozunitor-1.3.14.exe`，换包后 `VERSION.txt` 写 1.3.15，
  用 WMI 起 `start-mozunitor.cmd`，`/api/setup/status` 报 `Mozunitor/1.3.15`。
- M1K：scp 到 `***REMOVED***\Mozunitor-1.3.15.tmp`，IPC `quit`，旧包留 `Mozunitor-1.3.14.exe`，
  换包后 `schtasks /run /tn Mozunitor`；同 SHA256，`/api/setup/status` 报 1.3.15。
- 同步：任务 `f490bb` 从重启前的 `waiting 设备离线` 恢复，跑完转 idle；推送 21,513 个文件 /
  10.18 GB、删除 89,681 个本地文件、4 个冲突；本机 `Sync` 58,506 / 21.0 GB，M1K `***REMOVED***`
  59,144 / 21 GB；本地归档保留 89,681 个 / 35.7 GB（30 天）。第二轮 stats 不变，无循环推回。
- M1K 的共享根是 `***REMOVED***`，不是 `D:\Sync`；其 5a0b42 的 2026-11-29 归档只有 384 个，
  本次删除方向几乎全是「远端已删 → 删本地」。
- 文档：本文件上条「未打包、未部署」已更正；部署目录 `个人\Mozunitor\AGENTS.md`、`NOTES.md`
  同轮更新。

## 2026-12-04 · 1.3.16：共享句柄、占用退避、硬链接归档与节点对暂停

- 现象：同步时其它应用读写被共享目录里的文件会报占用；远端拉取覆盖本地时也反复撞「另一个程序正在使用此文件」。
  根因是 `_push_file` / `_hash_file` 用普通 `open` 整段持读句柄，Windows 下未共享删除权限。
- A 共享句柄：`sync._open_shared_read` 在 Windows 用 `CreateFileW`（`FILE_SHARE_READ|WRITE|DELETE`）
  加 `msvcrt.open_osfhandle`，POSIX 直接打开；哈希与上传都走它。
- C 占用退避：`_is_busy_error` 认 `WinError 32/33` 与 `EBUSY/ETXTBSY`；`_apply_plan` 命中后按文件
  退避 15/30/60/120/300 s，保留分片，不计 `attempts`，其它文件继续。
- E 硬链接归档：删除路径的共享端归档改用同卷 `os.link`，归档时间写边车 `.mozu-at`，`tombstones`、
  `archive_entries`、`prune_archive` 都读边车；跨卷或链接失败回退复制。本地任务归档仍复制。
- P 暂停传播：暂停是节点对语义。`engine.set_enabled` 原子写 `.state/fileshare/sync_pause.json`，
  对端每轮与传输中每 5 s 用新 op `sync_pause` 查询；命中后任务进 `waiting`（原因「对端已暂停同步」，
  15 s 重试）。删除任务走 `engine.remove_task` 同步清注册表；旧版本/设备通道回 `E_OP` 按未暂停降级。
- R 只读目标：拉取 `os.replace` 与本地删除 `os.remove` 前先清只读位。Windows 上目标带 `ReadOnly`
  会报 `WinError 5`（不是 32/33），不退避、每轮重试同一个文件；M1K 实测卡在
  `***REMOVED***\hust-design\.git\objects\fe\…`。
- 共享冲突分类：服务端 `open` 撞上其他程序独占时也是 `PermissionError`（winerror 32），原先被
  统一映射成 `E_IO`「没有权限」，任务每轮失败。协议改为 winerror 32/33 → `E_BUSY`，同步端
  `_is_busy_error` 认 `E_BUSY` 并按占用退避；M1K 实测卡在 `.git/objects` 的对象文件。
- 验证：`fileshare_sync_selftest` 112 PASS、`fileshare_snapshot_selftest` 56 PASS、新增
  `fileshare_handles_selftest` 21 PASS（句柄/只读/退避/硬链接/暂停）；其余 9 个自检 exit 0。
- 文档：`docs/SPEC-FILESHARE.md`（`sync_pause`、暂停、占用、硬链接）、`docs/android/SYNC.md`、
  新增 `docs/android/FILESHARE-CONTRACT.md`（给 Android Agent 的协议与文件操作契约）、`README.md`、
  `AGENTS.md`；版本 1.3.16。打包与双机部署见下条。

## 2026-12-04 · 1.3.16 打包与双机部署

- 构建：`dist\Mozunitor.exe` 首版 28,817,192 字节（SHA256 `B44FD3D1…78FA`）；补「扫描每 256 个目录、
  清单每页查暂停」后重建为 28,816,225 字节（SHA256 `D106507F…F328`），两台机器终版一致。
- 本机：IPC 纯文本 `quit` 停旧实例 → 留 `Mozunitor-1.3.15.exe` → 换包、`VERSION.txt` 1.3.16 →
  WMI 拉起 `start-mozunitor.cmd`；`/api/setup/status` 报 1.3.16。`icacls` 收紧 `.state` 仍超时 60 s，
  面板约 3 分钟后才可用（预存问题）。
- M1K：scp 到 `Mozunitor-1.3.16b.tmp` → IPC quit → `Move-Item` 覆盖 → `schtasks /run /tn Mozunitor`；
  同 SHA256，版本 1.3.16。
- 暂停实测：本机 `f490bb` 置 `enabled=false` 后注册表写入 `m1zukiri`，M1K `b1e7c4` 15 s 内转
  `waiting`（原因「对端已暂停同步」）。重启后本机任务仍 paused、M1K 仍 waiting，注册表持久化有效。
- 发现两侧互为镜像的任务：`f490bb`（Desktop\Sync ↔ M1K 5a0b42）与 `b1e7c4`（***REMOVED*** ↔ 本机 2fc61c）
  互相回灌，本机 `Sync` 已涨到 258,277 个文件；f490bb files=68,667、out≈42.0 GB、conflicts=63，
  b1e7c4 files=181,002、in≈80.6 GB、conflicts=66。两个任务当前都停着，待定保留哪一侧。

## 2026-12-05 · 只保留 M1K 任务；只读目标与 E_BUSY 修正

- 保留 M1K `b1e7c4`，删除本机 `f490bb`（`POST /api/fileshare/sync {"op":"remove"}`），
  `sync_pause.json` 清空，`b1e7c4` 随即恢复。
- 恢复后卡在 `hust-design/.git/objects/...`、`MiaCode.../.git/objects/...`：目标带只读位，
  `os.replace`/`os.remove` 报 `WinError 5`，协议回 `E_IO`，每轮重试都不会好。
- 修复：同步端 `_clear_readonly`（拉取替换、删除本地前）；协议端 `_clear_readonly`
  （`write` 替换、`move` 目标、`delete` 删除前）；`PermissionError` 只在 winerror 32/33 回
  `E_BUSY`，其余回 `E_IO`；`_is_busy_error` 同时认 `FileshareError("E_BUSY")`。
- 测试：`fileshare_handles_selftest` 24 PASS（新增服务端删/覆盖只读文件两项）、
  `fileshare_sync_selftest` 112 PASS。
- 构建：28,817,075 字节（`2C3C7540…127C`）→ 28,817,208 字节（`8F0D2045…BB87`）→
  终版 **28,818,055 字节（SHA256 `BFBCC86C1BFE99E2F93BE8DE6B75BCE0916E3A7533942F1ECF7FC72C2778595FF`）**，
  双机部署，`/api/setup/status` 均为 1.3.16。
- 结果：`b1e7c4` 越过只读对象，`state=idle`、error 空、files=181,019、deletes=24,335。
- 坑：M1K 面板启动期间看护进程会再拉起一份，出现 4 个 `Mozunitor` 进程（两组实例）；
  需等 8090 起来后按启动时间杀掉晚起的一组，否则两个实例都会跑同步引擎。
- 清理镜像残留：删除本机 258 个冲突副本 + 8 个 `.mozu-part`（1.42 GB）、M1K 258 个冲突副本
  （1.41 GB）；Unity 包里名字含 conflict 的 35 个正常文件保留（引擎命名正则只认 `.conflict-<名>-日期`）。
- 收敛：base 115,043、本机 115,060（余下 17 个全是 `.sync` 元数据）、M1K 115,944（PowerShell 含
  junction）、`base_not_local=0`，两端 conflicts=0，`b1e7c4` 在 idle/scanning 间巡检、无 error。

## 2026-12-05 · 1.3.17：冲突面板重做与行内处置

- 面板按扫描根分组、组内按副本时间倒序；支持搜索与「文本 / 二进制 / 当前文件缺失」筛选；
  任务行的「冲突 N」改成本机现存副本计数，不再读累计 `stats.conflicts`。
- diff 改成带新旧行号的着色网格；详情头方向改为「冲突副本 → 当前文件」，避免把 `+` 侧读反。
- 行内处置走 `POST /api/fileshare/conflict`：`keep_current` 先归档副本再删；`use_copy` 先归档当前文件、
  清只读位，再用副本原子覆盖。扫描根只认 `share:<id>` / `sync:<task_id>`，动作写 `fileshare_conflict` 审计。
- 代码：新增 `mozunitor/fileshare/conflicts.py`（路径校验、归档、覆盖/保留）；`_fileshare_conflict_roots`
  带 `archive_id`；GET 回 `total/truncated`；前端打开面板每 10 s 刷新，关闭即停。
- 验证：新增 `tools/fileshare_conflict_selftest.py`（12 项，覆盖覆盖/保留/只读/缺失/越界）。
- 验证：13 个自检全部 exit 0；`ui_fileshare_check.py` 74/74（新增冲突列表、着色差异、行内按钮断言）。
- 打包：首构建 28,829,375 字节 `5C214680…` 部署后发现 `POST /api/fileshare/conflict` 未登记，
  `authz` 回 405；补 `authz.py` 路由后重建 **28,830,866 字节 `D35CE467…F6D56F`**，双机部署，
  `/api/setup/status` 均 1.3.17；M1K 启动又出现两组进程，等 8090 起来后杀掉晚起一组。

## 2026-12-05 公开仓库同步（含安卓客户端）

- 把 `feat/1.2-mesh` 从 `5c12780` 推到 `7be6618`，共 116 个提交；远端首次包含安卓客户端
  （`android/` Kotlin + Compose 工程）与 `docs/android/` 设计与验收记录。
- README 新增「安卓客户端」章节（面板发现、只读登录、总览与服务入口、操作与历史、设备桥、
  构建与验收命令）；目录表补 `android/`。
- 推送前做了一次历史脱敏：手机/面板/对端地址、测试口令、本机路径与用户名在 116 个未推送提交里
  全部替换为 `<phone>`/`<panel>`/`<test-pass>`/`***REMOVED***`/`<admin>` 等占位；含控制字节的
  `STATUS.md` 版本用 blob 级字节替换补齐。推送用 `--force-with-lease`（指定旧值 `5c12780`）。
- 脱敏后复验：`git log -S` 对地址、口令、路径、用户名均为 0 命中；Android 单测与
  `security_selftest` 在脱敏后的工作树上通过。
- 随后把 main 快进到同一提交（3489c7e..80f785b，纯 fast-forward、无 merge commit），首页默认分支已显示 1.3.17 与安卓客户端。
- 仍本地保留：`decisions.tsv`（编排决策日志）与 `docs/PLAN-ANDROID.md`（迁移计划），按约定不入库。

## 2026-12-06 · 1.3.18：开发与生产分离

- 目标：源码目录只放代码与测试；运行时数据、构建产物、生产安装互不混用。
- 路径：新增 `mozunitor/paths.py`，统一 `program_dir()` / `data_dir()` / `state_dir()` / `log_dir()` /
  `config_path()` / `webview_dir()` / `mutex_name()`。冻结运行 `DATA_DIR` = exe 目录；源码运行 =
  `%LOCALAPPDATA%\Mozunitor\dev`；`MOZU_DATA_DIR` 可整体改根，`MOZU_STATE_DIR`/`MOZU_LOG_DIR`/
  `MOZU_CONFIG`/`MOZU_WEBVIEW_DIR`/`MOZU_MUTEX` 单项覆盖。开发互斥量 `Local\MozunitorApp-dev`，
  默认端口 8199，可与生产 8090 同时运行。
- 安全状态：`SecurityState` 增加 `data_dir`，审计写 `DATA_DIR\logs\security.jsonl`；token、凭据、
  会话密钥都按 `DATA_DIR` 解析；`fileshare/limit.py` 的状态目录判断委托 `paths`。
- 迁移：把源码树的 `services.json`、`.state`、`logs` 复制到 `%LOCALAPPDATA%\Mozunitor\dev`，
  删掉陈旧的 `app-ipc.json`，开发配置端口改 8199。开发实例启动后 8199 返回
  `Mozunitor/1.3.18`，源码树的 `.state`/`logs`/`services.json` mtime 与大小不变。
- 构建：新增 `tools/build.py`，产物 `..\Mozunitor-build\dist\Mozunitor-1.3.18.exe` 与 `sha256.txt`，
  中间文件在 `work/`、`spec/`、`meta/`。首构建 **28,852,014 字节，SHA256
  `CAB776C8CE0B8A85F1B6D7970FB5EA9808590F5E96B4C1EDD90F2549A1F04B99`**。
- 部署：新增 `tools/deploy.py`，经 IPC 停实例、当前 exe 改名为 `Mozunitor-1.3.17.exe` 作回滚点、
  复制并校验 SHA256、写 `VERSION.txt`；`--prune` 把其余 18 个历史 exe 移入 `archive\`。
  本机生产已升到 1.3.18，8090 返回 `Mozunitor/1.3.18`；M1K 仍是 1.3.17。
- 测试：`security_selftest`、`security_http_selftest`、`service_interface_selftest`、
  `app_shell_selftest`、`paths_selftest`、`ui_fileshare_check`（74）、`fileshare_sync_selftest`（112）、
  `fileshare_snapshot_selftest`（56）、`fileshare_webdav_selftest`（35）、`fileshare_handles_selftest`（24）、
  `fileshare_conflict_selftest`、`device_channel_selftest`、`device_sync_api_selftest` 全部 exit 0。
  `device_channel_selftest` 与 `device_sync_api_selftest` 原先读 `ROOT/logs/security.jsonl`，数据目录
  改根后读不到，均已改为 `tmp/logs/security.jsonl`。
- 清理：经用户确认后删除源码树的 `.state`、`logs`、`services.json`、`dist`、`build`、
  `Mozunitor.spec`、`tempcheck_account_mesh.log` 与全部 `__pycache__`，以及整个 `temp/`
  （2148 个文件 / 917.6 MB）。源码树现在只留代码、测试与文档；`decisions.tsv`、
  `docs/PLAN-ANDROID.md` 保留。
- 坑：本机 FlexNet 的 `bned.exe`（父进程 `lmgrd.exe`）长期占用 8341，`mesh_selftest` 与
  `mesh_discovery_selftest` 会假失败（`WinError 10013` / 实例起不来）；用临时副本把端口改到
  8741/8742 与 8751/8752 后两者均全 PASS。生产 mesh 隧道还会占 8091，开发端口因此选 8199。
- 坑：新 exe 首次启动在 `prepare_state_dir` 收紧 ACL 时会等 `icacls` 超时 60 s（本机历史同样存在），
  IPC 与 8090 会晚约 3 分钟就绪，不是启动失败。
## 2026-12-07

- 1.3.18 推送 `origin/main`：远端 main 于 12-05 被另一台机器强制改写为脱敏历史
  （`4a8e2bf`，私有路径/IP 替换为 `***REMOVED***`），与本地 `87f85d9` 树只差 5 个文档。
  未 force push；用 `git rebase --onto origin/main 87f85d9 main` 重放本地两个提交，
  解决 `AGENTS.md` 路径冲突后得到 `139e32c`/`693320f`，推送 `4a8e2bf..693320f`。
  之后 `main` 以远端脱敏版为准。
- 部署 M1K 1.3.18：停 IPC -> 回滚点 `Mozunitor-1.3.17.exe` -> 20 个历史 exe 移入
  `archive\` -> scp + SHA256 校验 -> 写 VERSION -> 计划任务启动。8090 返回
  `Mozunitor/1.3.18`，IPC 51569/pid 22384；启动日志在 13:03:08 与 13:03:18 各记一次
  启动，13:03:30 第二次走后台 ping 后退出，最终只有一组实例，不是双实例。
- 同步任务 `b1e7c4` 部署后 `scanning`，files=181,240、conflicts=66、deletes=139,380
  （累计）；`sync_pause.json` 为空。`deletes` 从 12-05 的 24,335 增至 139,380，当前
  文件数未变，按长期累计理解。
- 坑：SSH 到 Windows PowerShell 传 `-Command -` 多行脚本只会执行首行；改
  `-EncodedCommand`（UTF-16LE base64）后稳定。
- 坑：`git rebase --continue` 会等编辑器，非交互执行要设 `GIT_EDITOR=true`。
