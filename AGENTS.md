# AGENTS.md · Mozunitor

<!-- profile
repo: M1zukiri/m1zukiri-profiles-md
modes: operations, engineering
stacks: python
platforms: windows
domains: -
contexts: -
-->

Windows 桌面监控面板：托盘应用 + 本机 HTTP 服务 + 无构建前端；每台机器各跑一份，节点用账号互相发现与认证，没有中心节点。公开仓库 `M1zukiri/Mozunitor`，当前 **1.3.18**（A=1 固定；A/B 只在用户要求升阶段时改，日常功能/修复走 C 位检查点）。1.3.0 新增：文件共享（WebDAV 映射、双向同步、共享快照与归档）；1.3.15 修正远端删除被同步反复推回的问题，并加同步任务级排除规则；1.3.16 同步读取改为共享句柄、占用按文件退避、删除归档硬链接、暂停按节点对生效；1.3.17 冲突面板分组/筛选/着色 diff + 行内处置（保留当前 / 用副本覆盖当前，覆盖前归档）；1.3.18 开发与生产数据/构建隔离（源码运行落 `%LOCALAPPDATA%\Mozunitor\dev`，构建落同级 `Mozunitor-build`）。

全局基线见 `~/.dsh/AGENTS.md`（第 0 节 profile 取用协议）。本文件只记本项目硬约束与坑；使用说明见 `README.md`，设计依据与实测见 `docs/SPEC.md`，进度见 `NOTES.md`。

## 架构

- 后端 `monitor_server.py` + `mozunitor/`（`security/` 身份与鉴权、`net/listeners.py` 监听面、`tls.py` 证书、`mesh/` 发现与客户端隧道、`services/contract.py` 服务契约、`fileshare/` 共享声明与 WebDAV 映射），只用标准库；唯一外部依赖 `cryptography`（TLS 与密钥）。
- 1.2.0 身份：每节点首启创建「用户名 + 口令」账号，`security/account.py` 用 PBKDF2 派生读/控制密钥；节点间 `POST /api/mesh/challenge` + `authenticate` 挑战应答，签 `mozm_` 会话（`security/mesh.py`）。1.1 的配对码/设备配对/SSH 中继保留，可并行。
- mesh：`mozunitor/mesh/discovery.py` 负责 LAN UDP 广播（38090）+ Tailnet 枚举；`client.py` 做挑战应答与字节流隧道；`tunnel.py` 在 `127.0.0.1` 为对端 exposed 服务建本地端口并做映射持久化。
- 入口 `app.py`：`pywebview` + `pystray` + `pillow`，后端同进程。Session 0 / SSH 等无交互桌面场景自动跳过窗口与托盘，只跑后端与对等互联（`has_interactive_desktop()` 的 `restype` 必须显式声明，否则判据静默失效）。
- 前端无构建：`static/app.js` 入口，`static/js/` 按职责拆 ES modules（`mesh.js` 管账号与节点面板；服务图标在 `icons.js`，可被 `services.json` 的 `icon` 覆盖）；`theme.css` 是 industrial-pixel-ui 主题原样副本，不直接改；皮肤都由 `themes.css` 按 `html[data-theme]` 重映射 token（`themes.js` 管选择与本设备记忆），`style.css` 只写本页布局。
- 部署形态：单文件 exe（PyInstaller onefile）。代码与静态资源在 `_MEIPASS`；冻结运行时可写状态（`services.json`、`.state/`、`logs/`）落 exe 旁边，源码开发运行落 `%LOCALAPPDATA%\Mozunitor\dev`。`ROOT`/`APP_DIR` 是安装目录，`BUNDLE_DIR` 是解包目录，`DATA_DIR` 是可写数据目录，三者不可混用；路径解析统一走 `mozunitor/paths.py`。

## 安全（1.1 起）

- 零隐式信任：回环也认证。所有 `/api/*` 走同一管线：listener 判定 → Host 校验 → 路由匹配 → 认证 → 授权（`read < write < admin`）→ CSRF → Content-Type → 限流 → 审计 → 安全响应头。
- 三套既有身份彼此独立：本地（launch token / 管理员口令 / `.state/local-token`）、设备（`mozd_`）、节点（`mozn_`）；1.2 增加 mesh 会话（`mozm_`，挑战应答签发，只读=同用户名、控制=同口令）。
- mesh 认证只在网络入口暴露：`/api/mesh/announce|challenge|authenticate` 公开但按来源限流；`/api/mesh/services` 需读权限，`/api/mesh/tunnel` 需写权限；隧道目标只接受服务声明的回环地址。审计事件 `mesh_auth_ok/failed`、`mesh_tunnel_open/close`。
- 账号：用户名派生只读密钥、口令派生控制密钥，两者只以派生值落盘；秘密不上网（HMAC 挑战应答）。用户名按秘密对待，文档与 UI 必须提示。
- 网络入口必须显式开启：`lan` 或 `tailnet`，绑具体地址 + CIDR 白名单，不用 `0.0.0.0`；网络类别为 Public 时拒绝开启。TLS 自签证书指纹可在安全页查看并被对端/客户端钉住（mesh 首次认证后 TOFU，指纹变化拒绝）。
- 初始化创建账号（用户名 + 口令，1.1.4 起没有 setup code）；完成后拒绝再次初始化。登录与 mesh 挑战都按来源地址限流。
- 口令只存 `scrypt` 哈希；token 只存哈希；`.state/`、`logs/`、真实 `services.json` 不入库。旧 `?token=`、`/api/auth`、`/api/credentials` 一律 410，不做兼容层。
- forwards 用短 TTL ticket（60 s、限次、绑服务/目标端口/来源 CIDR）；转发代理只绑网络入口 IP，ticket 核销后下发 HttpOnly Cookie 供子资源复用。
- 请求体上限按路径取：只有 `POST /api/device/channel` 是 **2 MiB**，其余 POST 一律 **64 KiB**（`monitor_server.py` 的 `do_POST` 里 `limit = 2 * 1024 * 1024 if path == "/api/device/channel" else 65536`）。改这个判断就同时改了通道与所有普通端点的行为，别顺手放宽。
- 设备作用域 API 只挂 `listener="network"`：`GET|POST /api/device/sync`、`GET /api/device/conflicts`、`POST /api/device/channel`（`mozunitor/security/authz.py`）。`/api/fileshare/*` 全部保持 `listener="local"`，手机经 network 入口访问不到是**设计**，不要为了顺手互通把本地端点放开。

## Android 客户端

- `android/` 是 Kotlin（Compose M3 + Navigation + ViewModel/StateFlow）客户端，单 `app` 模块、包名 `com.mozunitor.app`，手写 `AppContainer` 注入，不引 Hilt/Koin。
- 构建：`JAVA_HOME` 指向 JDK 21（`<jdk21>`）、`ANDROID_HOME` 指向 SDK；**工程路径含中文时 Gradle 8.13 的 test worker 会 ClassNotFoundException**，一律 `subst <盘符>: <worktree>` 后从盘符的 `android` 目录构建。
- 每个面板一套 `OkHttpClient` + `CookieJar`；登录后非安全方法带 `X-Mozunitor-CSRF`；401 清会话、403 分 CSRF/权限、409 是重启锁。
- TLS 只认 TOFU SHA-256 叶子指纹：`/api/security` 的指纹在 `network.tls_fingerprint`（**不是顶层**），首次确认后写 DataStore，指纹变化一律拒绝。
- WebView 只允许「HTTPS + 与面板同 host」在主框架内导航（不看端口，`fwd_port` 转发页要用）；Basic Auth 与 SSL 放行按端口全等；退出页面清 Cookie 与 WebStorage。
- 设备令牌 `mozd_` 只存 Keystore 加密的 SharedPreferences，日志与 UI 不出现完整令牌；设备 API 用 `Authorization: Bearer mozd_...`。
- 测试与验收：`***REMOVED***\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`；真机/模拟器验收独占 `emulator-5554`，装包会互相覆盖，不要 `pm clear` 别人的面板。

## 配置与只读边界

- `services.json` 是唯一配置入口；仓库只放 `services.example.json`，真实配置不入库。
- 1.2 服务接入契约：`services[].interface`（version 1）声明 lifecycle 四类（status/start/restart/stop；不能执行写 `unsupported` + 原因）、`mesh.expose` 与 `advanced.panels/settings/actions`。加载与写回都走 `mozunitor/services/contract.py` 校验，错误带 `services[i]...` 路径，面板逐条展示；离线用 `python tools\validate_services.py [--config ...]`。无 `interface` 的旧服务按旧字段回落并在面板标「未声明接口」。
- 被监控服务默认只读。唯一例外：服务在 `services.json` 里显式声明的 `settings` 或 `interface.advanced.settings` 白名单参数，经 `/api/service-settings` 写入（写前确认 + 审计）；`advanced.actions` 与旧 `ops` 走 `/api/op`，只有 `level: "write"` 持重启锁。
- mesh 服务通路：`interface.mesh.expose=true` 且 `target` 为回环地址的服务才进目录；对端以 `127.0.0.1:<端口>` 出现（默认沿用声明端口、冲突顺延、面板可覆盖），端口映射落 `.state/mesh/ports.json`。服务自身配置由 Agent 按 `docs/SERVICE-INTERFACE.md`/`docs/MESH-TUNNEL.md` 改，不引入中间层。
- 1.3 文件共享：保留隧道服务 `fileshare`，不写进 `services.json`、不进 `/api/mesh/services` 目录；共享声明走 `.state/fileshare/shares.json`，路径按 realpath + 重解析点校验，状态目录/程序目录/盘根一律拒绝。本机 WebDAV 代理只绑 `127.0.0.1`、路径带随机令牌（匿名回环，不做账号认证），盘符由 `net use` 管理、启动时按 `.state/fileshare/mount.json` 恢复；盘符只在交互会话可见。WebDAV 单文件上限默认 50 MB，设置页「解锁上限」经 `ShellExecuteW("runas")` 拉起自身临时子进程（`--webdav-limit-unlock`）改注册表并重启 WebClient；子进程只接受状态目录下的固定状态路径与固定目标值，不能当任意写入口。同步引擎（`fileshare/sync.py`）任务存 `.state/fileshare/sync.json`、base 快照在 `.state/fileshare/sync/<id>.json`、断点续传状态在 `.state/fileshare/xfer/<id>.json`、删除归档在 `.state/fileshare/archive/<id>/<日期>/`（30 天）；后台 2 s 巡检，同任务间隔按规模自适应（≤5000 文件 5 s，≤5 万 30 s，更大 60 s）；远端清单走 `manifest_sig` + `manifest_page` 分页（服务端 30 s 快照缓存，写/删/移动即时失效），上传/下载续传走协议 `part` 与 `.mozu-part`；首同步懒哈希，只有 size+mtime 不一致的候选才读内容；`.sync` 元数据目录（Resilio 等）不参与同步。共享另可配 `archive_days` / `snapshot_hours` / `snapshot_keep`，快照存 `.state/fileshare/snapshots/<共享>/<时间戳>/`（同 size+mtime 用硬链接去重），协议删除/覆盖前回调写共享归档，快照与归档清理由 300 s 巡检按配置执行。
- 1.3.15 的删除记忆与排除规则：任务字段 `ignore`（`fnmatch` 通配、每行一条）在**扫描与计划两处**生效，命中目录整棵剪枝，base 旧记录保留、取消排除后继续参与比较；共享归档索引同时充当删除记忆，协议 `tombstones` 按 `since/cursor` 分页返回 `{path, at, size}`，引擎只对「远端已不存在且 base 无记录」的路径使用（本地 mtime 不晚于 at 且 size 相同 → 本地归档后删除；否则 push+conflict）。`_archive_safe` 写完归档必须调 `_invalidate_tombstones`，否则 20 s 的 `_TOMB_CACHE` 会让同一轮删除看不见；反向的「覆盖写也归档」不会误伤，因为远端存在的路径不查墓碑。手机端 `DeviceFileshareClient.tombstones` 直接抛 `E_OP`，引擎记 unsupported 后不再查。
- `<LLMDEPLOY>` 的 `rag_server.py` 只经 `ast` 解析取字面量；`<SILLYTAVERN>` 只读白名单标量与连接视图；被监控服务的自启动项与配置文件不读不改。
- `logs` 白名单不得包含会原文回显 token 的日志（如 DSH 的 `web-*.log`、面板自己的 `panel.out/app.out`）。

## ops 与脚本

- 脚本操作声明在 `services.json` 的 `ops` 里，执行体在 `tools/ops/<service>/`；路径越界拒绝，扩展名只允许 `.ps1/.py/.cmd`，单次超时 30 s（上限 300 s），输出上限 256 KiB。
- 参数只经环境变量下发：`MOZU_SCRIPT_PATH`、`MOZU_ROOT`、`MOZU_SERVICE_ID`、`MOZU_SERVICE_NAME`、`MOZU_OP_ID`、`MOZU_NODE_ID`，未知表单字段为 `MOZU_FIELD_<NAME>`；op 声明里的 `env` 原样下发（配置态地址放这里，脚本里不留私有地址）。
- 打包后脚本在 `_MEIPASS`，安装根由 `MOZU_ROOT` 下发：脚本里的 `Get-MozuRoot` 必须先认它。
- 只有 `level: "write"` 的脚本才持重启锁；`format` 必须显式（解析失败如实报错，不静默回退）。
- 脚本里若拉起长驻服务，必须自己在脚本内经 WMI；直接 `Start-Process` 会进面板的 Job，面板一死就被带走（2026-09-17 事故）。

## 进程与启动

- 面板是拉起者：Job 继承、WMI 脱离、先杀守护进程再杀主目标；启动失败如实上报，端口仍被占就再杀一遍。
- 终止必须可验证：kill 逐个 PID 报告成功/拒绝；restart 仅在 kill 明确 `denied` 时失败并提示提权，不执行启动脚本； kill 成功后脚本拉起的新进程重新占端口不算失败。操作前按 `kill_port` 的属主进程做 `PROCESS_TERMINATE` 预检，不可终止时置灰并给出「去提权」。
- 按名清理（`stop.kill_first` / `kill_first_remote`）必须能限定路径：同名不同路径的进程真实存在（Ollama 与 Bonsai 的 runner 都叫 `llama-server.exe`），只按名会把别家的模型杀掉；每项可写成 `{"name": "llama-server", "path_contains": "\Ollama\lib\ollama\\"}`，路径读不到时不终止并单独报出。
- 提权：设置 → 权限 提供「以管理员身份重启」（UAC + 接管等待）与「启动时提权」开关（偏好存 `.state/app-prefs.json`）；立即提权只允许本机管理员，测试用 `MOZU_NO_ELEVATE=1` 禁用。
- 改环境变量对已在运行的父进程无效：启动器要自己显式 set 关键绑定变量，别依赖继承（2026-10-13 实测）。
- 单实例：命名互斥量 + `.state/app-ipc.json` 的 IPC；重复启动只唤起已有窗口，带 `--background` 的重复启动只发 `ping`。
- 托盘只认双击：pystray 在 win32 上**单击**（`WM_LBUTTONUP`，`_win32.py:200`）就调用默认项，所以默认项不能直接绑 `show_window`；`app.tray_double_click()` 按 `GetDoubleClickTime` 判定，`tools\app_shell_selftest.py` 守着这条。
- 启动形态：`--background`（开机自启的 `Startup\Mozunitor.lnk` 里带）建隐藏窗口、不置前，也不给已有实例发 `show`；「开机时启动 / 后台启动」存 `.state/app-prefs.json`，快捷方式由 `mozunitor/startup.py` 写（`MOZU_NO_AUTOSTART=1` 时只拒绝写入）。
- 生产部署：本机 `Mozunitor-prod\`（1.3.18，回滚点 `Mozunitor-1.3.17.exe`，其余历史 exe 在 `archive\`），M1K `***REMOVED***\`（1.3.18，回滚点 `Mozunitor-1.3.17.exe`，历史 exe 在 `archive\`；计划任务 `Mozunitor` 指向同一启动脚本，`RunLevel=HighestAvailable`，脚本带 `--background`）。真实 `services.json` 与 `.state` 只存在部署目录；源码开发数据在 `%LOCALAPPDATA%\Mozunitor\dev`，两边互不读写。
- 同步读文件必须走 `sync._open_shared_read`：Windows 下 `CreateFileW` 要显式声明 `argtypes`/`restype` 并传 `FILE_SHARE_READ|WRITE|DELETE`，否则整段传输独占文件，其它应用改名/删除报 32。`_is_busy_error` 只认 `WinError 32/33` 与 `EBUSY/ETXTBSY`，别把 `EACCES` 一律当归类。
- 暂停是「节点对」语义：`engine.set_enabled` 同时改 `sync_pause.json`，对端用 `sync_pause` 查；只改 `enabled` 会出现一侧停、另一侧继续写。`sync_pause.json` 必须原子写，删除任务走 `engine.remove_task` 才会清注册表。
- 归档硬链接只用于删除路径（`archive_copy(..., link=True)`），归档时间写 `.mozu-at` 边车；`archive_entries`/`prune_archive` 读边车，`utime` 硬链接目标会改原文件 mtime。
- 服务端 `write`/`move`/`delete` 前必须 `protocol._clear_readonly(target)`：Windows 只读目标让 `os.replace`/`os.remove` 报 `WinError 5`，协议回 `E_IO` 后每轮重试都不会好，退避也无效。
- 协议 `_dispatch` 的 `PermissionError` 只在 `winerror in (32, 33)` 时回 `E_BUSY`，其余（含 5）回 `E_IO`；同步端 `_is_busy_error` 同时认 `FileshareError("E_BUSY")`，不要把 `EACCES` 当占用。
- 冲突处置只走 `mozunitor/fileshare/conflicts.py`：`targets` 用 realpath 前缀 + 文件名正则挡越界与伪副本；`use_copy` 必须先归档当前文件、清只读位，再 `os.replace`；`keep_current` 先归档副本再删。`POST /api/fileshare/conflict` 的 `root` 只认扫描根 key（`share:<id>` / `sync:<task_id>`），审计写 `fileshare_conflict`。
- M1K 的开机自启是计划任务，不是启动目录快捷方式：「设置 → 启动」的两个开关只写 `Startup\Mozunitor.lnk`，在 M1K 上切它会建出重复快捷方式、取消也停不掉任务。

## 保活与节点互联

- 保活参数：`KEEPALIVE_DOWN_STREAK=3`、`KEEPALIVE_BACKOFF_S=(60,120,300)`、`KEEPALIVE_MAX_FAILS=5`；「已恢复」的判定必须在「已暂停」之前；状态经 `/api/state` 的 `item["keepalive"]` 暴露，`max_fails` 由后端下发，前端不写死。
- 跨机可见性只走 mesh：本机不注册「替对端探测/操作」的服务（`probe.kind` 没有 `remote-port`，`where` 只接受 `local`），对端服务由对端自己的面板监控；本机要看对端状态走 peer 卡片与 mesh 隧道。
- 节点互联（1.1）：一次性配对码 → `mozn_` token → 双方证书指纹互钉；`peers.list` 只负责轮询清单，不承担鉴权。
- 节点互联（1.2）：`mesh` 段 + 账号挑战应答 + `/api/mesh/tunnel`；发现靠 LAN 广播/Tailnet 枚举，认证失败不进入节点列表；隧道端口由 `TunnelManager` 巡检维护。

## 构建与发布

- exe：`python tools\build.py`（可 `--out 目录`）。产物固定落源码仓库同级 `Mozunitor-build\dist\Mozunitor-<版本>.exe` 与 `sha256.txt`，中间文件在 `work\`、`spec\`、`meta\`；不要再手工在仓库根跑 PyInstaller，构建过程不得改写 `static/icon.svg`。
- 部署：先 `python tools\deploy.py --dry-run --prune` 核对，再 `python tools\deploy.py --prune --start`。脚本经 IPC `quit` 停实例、把当前 exe 改名成 `Mozunitor-<旧版本>.exe` 作回滚点、复制并校验 SHA256、写 `VERSION.txt`，`--prune` 把其余历史 exe 移入 `archive\`。生产目录默认 `Desktop\个人\Mozunitor-prod`，可用 `MOZU_DEPLOY_TARGET` 覆盖。
- 数据目录：冻结运行 `DATA_DIR` = exe 目录；源码运行 = `%LOCALAPPDATA%\Mozunitor\dev`。`MOZU_DATA_DIR` 可整体改根，`MOZU_STATE_DIR`/`MOZU_LOG_DIR`/`MOZU_CONFIG`/`MOZU_WEBVIEW_DIR`/`MOZU_MUTEX` 单项覆盖；`MOZU_ROOT` 仍指程序根（ops 脚本用）。开发实例默认端口 **8199**、互斥量 `Local\MozunitorApp-dev`，可与生产 8090 同时运行；生产侧的 mesh 隧道也会占 8091 等端口，开发端口不要选 8091。
- 开发运行：`python app.py`，首次会自动在 dev 数据目录生成 `services.json`，**不要**再往仓库根复制 `services.json`。
- 图标母版只有 `mozunitor/branding.py` 的 16×16 `PATTERN`：窗口/托盘 ICO 由它运行时生成到数据目录的 `.state/`（每次启动重写），favicon `static/icon.svg` 由 `tools/make_icon.py` 同源生成，改图标只改母版再重跑工具。`static/icon.svg` 不要手改。
- `--add-data` 必须用绝对路径：配 `--specpath` 改了 cwd 后相对路径会找不到。排除大模块后体积从 70 MB 降到 28 MB 左右。
- 发布：打 tag `vX.Y.Z` 并建 GitHub Release，资产只含 exe。当前网络下 `github.com:443` 不通，推送用 `ssh://git@ssh.github.com:443/M1zukiri/Mozunitor.git`（密钥 `~/.ssh/id_ed25519_github`）。
- 版本号同步点：`monitor_server.py` 的 `SERVER_VERSION`、`mozunitor/__init__.py` 的 `__version__`、`tools\app_shell_selftest.py` / `tools\security_selftest.py` / `tools\security_http_selftest.py` 的横幅。

## 测试与验收

- 提交前必跑（全部 exit 0）：`python tools\security_selftest.py`、`python tools\security_http_selftest.py`、
  `python tools\paths_selftest.py`、`python tools\mesh_selftest.py`、`python tools\mesh_discovery_selftest.py`、
  `python tools\service_interface_selftest.py`；
  改过 `app.py` 的托盘/IPC 再加 `python tools\app_shell_selftest.py`（不建窗口，桩测点击判定与参数解析）；
  1.3 文件共享再加 `python tools\fileshare_selftest.py`（双实例经隧道读写、WebDAV 语义、只读/越界拒绝、
  真实隧道下同步上传/拉取/删除/冲突）与 `python tools\fileshare_webdav_selftest.py`（假 peer 的代理方法集）、
  `python tools\fileshare_sync_selftest.py`（假 peer 的同步引擎：冲突/归档/只拉取/离线/断点续传/墓碑/排除规则）、
  `python tools\fileshare_snapshot_selftest.py`（快照去重、安全恢复、归档清理、磁盘保护）、
  `python tools\fileshare_handles_selftest.py`（共享句柄、占用退避、硬链接归档、节点对暂停）、
  `python tools\fileshare_conflict_selftest.py`（冲突副本处置：覆盖/保留/只读/越界）；改过 `.ps1`
  再跑 `python tools\check_bom.py`。
  前端改动跑 `python tools\ui_mesh_check.py` 与 `python tools\ui_fileshare_check.py`（Playwright/Edge，
  含 1440×900 与 1280×720 无横向溢出断言）；`mesh_discovery_selftest.py` 覆盖发现→红点→添加设备窗口→
  连接→设备栏/隧道的完整 UI 流程。
- 文件共享测试一律带 `MOZU_FILESHARE_NO_MOUNT=1`（禁用真实盘符）与独立 `MOZU_FILESHARE_WEBDAV_PORT`；
  UI 与前端的提权入口再加 `MOZU_FILESHARE_NO_ELEVATE=1`（不弹 UAC，POST 直接 409）；真实 `net use`
  与真实 UAC 只做人工验收，不进自动测试。
- 回归用隔离实例：`MOZU_DATA_DIR` / `MOZU_CONFIG` / `MOZU_STATE_DIR` / `MOZU_ACTION_LOG` 指向系统临时目录（`tempfile`），独立端口；不碰真实 `services.json`、不写真实运维日志。改过数据目录解析后，读审计的测试也要跟着读 `MOZU_DATA_DIR\logs\security.jsonl`。
- mesh 双实例测试必须显式配不同 `mesh.discovery.port` 或关闭发现（同一 UDP 端口会冲突）。两个 mesh 测试硬编码 8341：本机 FlexNet license manager 的 `bned.exe` 会长期占用该端口，表现为 `WinError 10013` 或实例起不来；先 `Get-NetTCPConnection -LocalPort 8341` 确认，必要时用临时副本把端口改到 8741/8742 跑取证，不要改仓库里的固定端口。
- 契约改动先跑 `python tools\validate_services.py --config services.example.json`，再跑两个 selftest。

## 平台坑

- PowerShell 脚本必须 UTF-8 BOM（无 BOM 会被按 ANSI 读，中文静默出错）；PowerShell 变量名不区分大小写，`[switch]` 参数与局部变量撞名会抛错。
- `requirements.txt` 必须带 UTF-8 BOM：旧 pip 按 locale 解码中文注释会崩溃。
- 本机与 M1K 的 SSH 走 BatchMode；远程执行 PowerShell 用 `-EncodedCommand`（base64 UTF-16LE）避免转义问题。
- 2026-11-12 曾 BSOD `0x154`（UNEXPECTED_STORE_EXCEPTION，dump 写入失败）；长跑前记录 uptime 与事件日志，重负载下载不要与浏览器实例并发。

## 文档分工

`README.md` 管使用；`docs/SPEC.md` 管设计依据与实测记录；`docs/SPEC-1.2.md` 管 1.2 节点互联与服务接入；
`docs/SPEC-FILESHARE.md` 管文件共享、WebDAV 映射与同步；
`docs/SERVICE-INTERFACE.md` 管服务 interface 契约与示例；`docs/MESH-TUNNEL.md` 管 mesh 隧道使用与排查；
`docs/MIGRATION-1.1.md` 管 1.0 → 1.1 升级；`NOTES.md` 按日期追加进度与历史；本文件管硬约束与坑。

<!-- BEGIN inline: stacks/python.md#deps sha=c81709bc -->
## 依赖

- **标准库优先**。加第三方依赖前先问：这件事非得在依赖里做吗。能一个包解决就不要两个。
- 依赖声明要么 `requirements.txt`，要么 `pyproject.toml`，不要两套并存。
- 中文 Windows 上 `requirements.txt` 必须带 **UTF-8 BOM**：旧 pip 按 locale 的 GBK 解码，
  中文注释会让 `pip install -r` 直接崩在 `UnicodeDecodeError`。
- 依赖树小的项目，`requirements.txt` 里只写直接依赖与最低版本，不锁全量传递依赖。
<!-- END inline: stacks/python.md#deps -->

<!-- BEGIN inline: stacks/python.md#editable-install sha=9388827c -->
## 可编辑安装与版本

用 `src` 布局 + `pyproject.toml` 的项目，本地安装走可编辑模式：

```bash
pip install -e ".[dev]"
```

- 依赖分 `dependencies` 与 `[project.optional-dependencies].dev`，测试工具只进 dev 组。
- 不要用 `pip install -e .` 省略 extras，否则 pytest 等开发依赖缺失。
- 不要靠 `PYTHONPATH` 拼路径暴露开发入口。
- Python 版本下限写进项目文档（如 `>= 3.11`），不要靠「本机能跑」。
<!-- END inline: stacks/python.md#editable-install -->

<!-- BEGIN inline: stacks/python.md#code-conventions sha=507ed624 -->
## 代码约定

- 路径一律 `pathlib.Path`，不要用字符串拼 `\`；读外部数据时用绝对路径。
- 日志用 `logging.getLogger(__name__)`，不要 `print` 打生产路径。
- 命名：函数与变量 `snake_case`、类 `PascalCase`、模块级常量 `UPPER_SNAKE_CASE`。
- 数据结构默认 `@dataclass(frozen=True, slots=True)`；确需可变语义时才用普通 `@dataclass`。
- 外部数据路径暴露为可覆盖的字段（构造参数或 dataclass 字段），测试通过覆盖路径注入，
  不要在模块顶层写死。
<!-- END inline: stacks/python.md#code-conventions -->

<!-- BEGIN inline: stacks/python.md#error-handling sha=0ee13135 -->
## 错误处理

三档分明，不要混用：

1. **解析器遇未知输入** → `warn` 并继续（容忍未知前缀、保留原始行），不要 crash。
2. **运行时数据缺失** → 抛带明确信息的异常，不要返回 `None` 让调用方猜。
3. **空输入** → 返回 `[]` 或空结构，不抛异常。
<!-- END inline: stacks/python.md#error-handling -->

<!-- BEGIN inline: stacks/python.md#docs sha=98461e28 -->
## 文档

- 对外 API 的 docstring 用 reStructuredText 风格（`:param:` / `:returns:` / `:raises:`），
  可用英文书写（面向行业惯例）；面向本项目的代码注释仍用中文。这个分工要在项目文档里写明，
  否则会被全局「注释用中文」一刀切。
- 模块内用 `Responsibility` / `Implementation outline` / `Edge cases` 三段说明契约。
<!-- END inline: stacks/python.md#docs -->

<!-- BEGIN inline: stacks/python.md#format-test sha=3140882f -->
## 格式化与测试

- 格式化 `black` + `flake8`（或项目既有等价物）；不要两套风格并存。
- 测试用 `pytest`，不要自造测试框架。
- 有 `--test` 或 `--self-check` 类入口的，要能脱离主流程单独跑。
<!-- END inline: stacks/python.md#format-test -->

<!-- BEGIN inline: stacks/python.md#directml-dll sha=d8a1e29e -->
## DirectML 与原生 DLL

onnxruntime-directml 依赖仓库根目录或同级的 CUDA / cuDNN `*.dll`。换机器或重装环境后先确认 DLL 齐全，再排查推理报错。

CPU 与 GPU 两条推理路径要同时维护：改识别参数或后处理时两边都验证。只测一条路径等于没测。
<!-- END inline: stacks/python.md#directml-dll -->

<!-- BEGIN inline: stacks/python.md#safe-print sha=04b59974 -->
## 控制台输出的编码兜底

Windows 下 Python 的 `sys.stdout.encoding` 默认是控制台代码页（如 cp936）。中文路径或非 GBK 字符会直接抛 `UnicodeEncodeError`。

统一走一个 `safe_print` 封装，在进程启动时显式设置输出编码，不要在每处 `print` 前单独处理。
<!-- END inline: stacks/python.md#safe-print -->
