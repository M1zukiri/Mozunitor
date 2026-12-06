# Mozunitor

一个本地优先的 Windows 常驻服务监控面板：托盘常驻，浏览器/内嵌窗口查看本机与已配对对端节点的
服务状态，卡片式操作，支持分级告警与服务参数调整。


## 特性

- **两台机器的统一面板**：每台机器各跑一份，通过 `/api/node` 对等拉取，没有中心节点。
- **账号互联（1.2.0）**：同一局域网/Tailnet 内自动发现节点，用「用户名 + 口令」挑战应答认证；
  同用户名可读、同口令可控制。不再需要一次性配对码才能看对端。
- **统一服务入口（1.2.0）**：对端声明 `interface.mesh.expose` 的服务，会在本机
  `127.0.0.1:<端口>` 出现（认证隧道），Ollama 客户端与网页前端都按本地地址直接用。
- **服务接入契约（1.2.0）**：每个服务用 `interface` 声明生命周期四类（状态/启动/重启/停止，
  不能做写 `unsupported` + 原因）与高级面板/可写参数；校验错误在面板逐条列出，
  Agent 可按 `docs/SERVICE-INTERFACE.md` 直接改配置，不需要中间层。
- **文件共享（1.3.0）**：共享目录经同一条 mesh 隧道映射成本机 `Z:` 盘，任意应用可直接选目录；
  支持双向同步（冲突副本、断点续传、离线自动等待）、共享级定时快照与归档，恢复前列完整名单。
- **开发与生产隔离（1.3.18）**：便携版数据留在 exe 旁边；源码运行的数据落到
  `%LOCALAPPDATA%\Mozunitor\dev`，构建产物落到仓库同级 `Mozunitor-build\`，源码树不再被运行时文件污染。
- **机器 → 级别 → 服务**：`core` 异常红色横幅并自动展开，`normal` 只给组头计数，`optional`
  不统计在线、默认折叠。
- **真操作**：重启 / 终止 / 打开服务入口 / 查看服务自己声明的面板；动作写入
  `logs/actions.jsonl`。
- **面板交互**：点服务行即在右栏展开详情，收起后列表回到全宽；页头图标按核心/常驻异常变色，
  双击跳到异常行；每行按服务类型显示像素图标。
- **主题切换**：设置里可选「工业浅青 / 海军蓝 / 暗夜色 / 极简灰」四套皮肤；选择只记在当前设备，
  配色锚点取自《配色设计速查手册》。
- **分级保活**：掉线服务自动拉起，连续失败退避并暂停，不刷屏。
- **服务参数**：只对 `services.json` 里声明的 `settings` 白名单参数开放写入（酒馆连接、RAG 温度、
  Ollama 加载默认值等），写前确认、写后审计。
- **零隐式信任（1.1.0）**：回环也要认证；设备/节点用一次性配对码换 token，token 只存哈希；
  网络入口必须显式开启（HTTPS + 自签证书 + CIDR 白名单），设备/节点按证书指纹钉住。
  旧 `?token=`、`/api/auth`、`/api/credentials` 已移除，升级步骤见 [迁移说明](docs/MIGRATION-1.1.md)。

## 下载

在 [Releases](https://github.com/M1zukiri/Mozunitor/releases) 下载：

| 产物 | 说明 |
| --- | --- |
| `Mozunitor-1.1.5-portable.exe` | 最近一版发布资产；1.2.0 与 1.3.0 从源码运行或按「构建」一节自行生成 |

> 1.3.18 把开发与生产彻底分开：源码运行的数据移到 `%LOCALAPPDATA%\Mozunitor\dev`，构建与部署改走
> `tools\build.py` / `tools\deploy.py`，产物落仓库同级 `Mozunitor-build`；便携版仍把数据放在 exe 旁边。
> 1.3.17 重做冲突面板：按目录分组、搜索与筛选、带行号的着色 diff，并可在面板内「保留当前」
> 或「用副本覆盖当前」（覆盖前归档当前文件）；任务行冲突数改为本机现存计数。
> 1.3.16 是本仓库前一版源码：同步读取本地文件改为共享读句柄（Windows 下其它应用可同时改名/删除/写入），
> 被占用时按文件退避；删除归档优先硬链接；暂停按「节点对」生效，一侧暂停两侧都停。
> 1.3.15 修正「远端已删、本地从未同步成功」的文件被反复推回（共享归档索引作为删除记忆），
> 并给同步任务加了按目录/通配的排除规则；1.3.14 删掉 SSH 中继与远端采集，跨机可见性只走 mesh；
> 便携版 exe 未随本次源码改动重建。
> 首次运行初始化会要求**用户名 + 口令**（口令至少 8 位），
> 之后可用「用户名只读 / 用户名 + 口令控制」两种登录方式。

> 便携版首次运行时会在 exe 旁边生成 `services.json`（来自 `services.example.json`）以及
> `.state/`、`logs/`；首次打开 <http://127.0.0.1:8090/> 设置管理员口令即可完成初始化
> （壳内窗口会自动登录）。请先按需编辑 `services.json` 里的服务与探针。
>
> 面板默认只监听 `127.0.0.1:8090`。需要局域网/Tailnet 访问时，在「设置 → 安全」开启 HTTPS 网络入口：
> 绑定具体网卡与端口（默认 8443）、设置 CIDR 白名单。

## 从源码运行

```powershell
python -m pip install -r requirements.txt
python app.py
```

首次运行会自动在 `%LOCALAPPDATA%\Mozunitor\dev` 生成 `services.json`（来自
`services.example.json`）、`.state\` 与 `logs\`，不需要往仓库根复制配置。开发实例默认监听
<http://127.0.0.1:8199/>，互斥量为 `Local\MozunitorApp-dev`，可与生产实例（8090）同时运行；
源码目录里不会再出现 `.state\`、`logs\`、`services.json`。

浏览器打开 <http://127.0.0.1:8199/>；托盘图标在任务栏溢出区，**双击**它才打开面板（单击不响应，
避免误触），关窗口只是收进托盘，后端与对端互联继续工作。开机自启与「后台启动」在
**设置 → 启动**：自启写成启动目录里的 `Mozunitor.lnk`，后台启动时只进托盘、不弹窗口。

也可以只跑后端（无托盘/窗口，适合服务器或调试）：

```powershell
python monitor_server.py
```

## 数据目录

| 运行方式 | 数据目录 | 说明 |
| --- | --- | --- |
| 便携版 exe | exe 所在目录 | `services.json`、`.state\`、`logs\` 跟着 exe 走，换机复制整个目录即可 |
| 源码运行 | `%LOCALAPPDATA%\Mozunitor\dev` | 与生产数据完全分离，默认端口 8199 |
| 显式覆盖 | `MOZU_DATA_DIR` | 整体改根；`MOZU_STATE_DIR`、`MOZU_LOG_DIR`、`MOZU_CONFIG`、`MOZU_WEBVIEW_DIR`、`MOZU_MUTEX` 可单项覆盖 |

`MOZU_ROOT` 仍表示程序根，只给 ops 脚本用；不要用 `MOZU_STATE_DIR` 拼配置路径。

## 配置

`services.json` 是唯一需要改的配置。最小结构：

```json
{
  "listen": {
    "local": {"host": "127.0.0.1", "port": 8090},
    "network": {"enabled": false, "mode": "lan", "bind": "", "port": 8443,
                "allowed_cidrs": ["192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12",
                                  "100.64.0.0/10"]}
  },
  "node": {"id": "local-node", "name": "本机"},
  "groups": [{"id": "local", "title": "本机服务"}],
  "services": [
    {
      "id": "my-service",
      "name": "我的服务",
      "group": "local",
      "tier": "normal",
      "probe": {"kind": "tcp", "host": "127.0.0.1", "port": 8080}
    }
  ]
}
```

- `probe.kind`：`tcp` / `http` / `process` / `task`。
- `tier`：`core` / `normal` / `optional`。
- `restart` / `stop`：声明如何重启或终止；不配 `stop` 就不显示终止按钮。
- `settings`：显式声明可写参数，详见 `services.example.json`。
- `listen.local` 是本机回环入口（仅 HTTP）；`listen.network` 是 HTTPS 网络入口，默认关闭，
  也可以在设置页开停与改白名单。
- 对端节点先在两端「节点互联」互相配对，再在 `peers.list` 里配置地址；把服务从对端暴露到本机
  用服务的 `interface.mesh.expose`（见 1.2.0 一节）。

### 1.2.0：mesh 与服务接入契约

```jsonc
"mesh": {"enabled": true,
         "discovery": {"enabled": true, "port": 38090, "interval_s": 10},
         "tunnels": {"bind": "127.0.0.1", "max_ports": 128}},
"services": [{
  "id": "ollama", "name": "Ollama", "group": "local", "tier": "normal",
  "interface": {
    "version": 1,
    "lifecycle": {"status": {...}, "start": {...}, "restart": {...},
                  "stop": {"unsupported": "原因"}},
    "mesh": {"expose": true, "target": "127.0.0.1:11434", "port": 11434, "protocol": "tcp"},
    "advanced": {"panels": [], "settings": [], "actions": []}
  }
}]
```

- `interface` 存在时四类生命周期必须齐全（不能执行写 `unsupported` + 原因）；旧式服务
  （无 `interface`）继续按 `probe/restart/stop/ops/settings` 运行，面板标「未声明接口」。
- mesh 需要两端账号一致（用户名=只读，口令=控制）；隧道只把服务映射到本机 `127.0.0.1`。
- 主页设备栏底部的「添加设备」按钮列出局域网/Tailnet 发现且未连接的节点（有候选时按钮右上角
  带红点），也可手动填 `IP:端口`；连接成功后对端快照进入设备栏，其 exposed 服务出现在本机端口表。
- 接入与隧道细节见 [SERVICE-INTERFACE](docs/SERVICE-INTERFACE.md) 与
  [MESH-TUNNEL](docs/MESH-TUNNEL.md)；改完配置跑 `python tools\validate_services.py` 校验。

### 1.3.0：文件共享

- 复用 mesh 隧道：共享目录以 `Z:` 盘出现在对端，服务隧道与文件隧道互不影响；访问要求控制级凭据。
- 双向同步、共享级快照与归档的配置与用法见下一节；`services.json` 不需要改动。

## 文件共享

1. 两台机器创建**同一个账号**（同用户名、同口令），并各自开启网络入口；文件访问要求控制级凭据。
2. 点顶栏「文件共享」→「＋ 添加共享目录」→ 选本机目录、命名、选只读或读写；同一表单里设置
   **归档保留天数**（默认 30，0=不归档）、**快照频率**（默认 24 小时，可关）与**快照保留份数**
   （默认 7）。共享卡片会显示「归档 30 天 · 快照 24h×7」。
3. 在「设备与共享」里展开对端，能看到它开放的目录；点「挂载」输入盘符（默认 `Z:`），
   之后任意应用都能像普通文件夹一样选择 `Z:\<设备>\<共享目录>`。
4. 只读共享在服务端拒绝写入；对端离线时盘符访问报网络错误，恢复后自动可用。
5. 需要断网也能用的目录用同步：展开远端设备的共享，点「同步…」，选本地目录与模式
   （双向 / 只拉取）。窗口底部「同步任务」可看进度、立即同步、暂停、**排除**或删除；「排除」给
   当前任务一组通配规则（每行一条，如 `论文/temp/**`、`*.tmp`），命中的文件不参与扫描与比较，
   适合放构建产物、临时目录。暂停按「节点对」生效：一侧暂停后，对端镜像任务也会在 15 s 内停下，
   恢复后两侧从断点继续。同步读取不独占文件，其它应用可以同时改名、删除或写入；确实被占用时
   该文件按 15 s→5 min 退避，不中断其它文件。对端离线时任务显示「等待对端」并按
   5 s→30 s→2 min→10 min 自动重试，上线自动继续；传输中断会从断点续传
   （`.state/fileshare/xfer/`），冲突会生成 `原名.conflict-<节点名>-<时间>` 副本。
6. 共享卡片的「快照」按钮列出历史快照，可立即补一份或恢复到某个时间点：恢复前会列出完整名单
   （恢复 / 覆盖 / 跳过），**只补缺失与覆盖不同内容，不删除快照之后新增的文件**；被覆盖的旧内容
   会先进共享归档，归档按共享配置的天数清理。
7. 冲突副本：窗口里的「冲突副本」按钮按共享/同步目录分组列出 `*.conflict-*`，可搜索、按文本/二进制/
   当前文件缺失筛选，点一行看着色 diff 与行号；二进制或超大文件只显示大小/时间。行内可以
   「保留当前」（删除副本）或「用副本覆盖当前」（当前文件先归档）；面板打开时每 10 秒刷新。
8. 盘符在 Mozunitor 启动时按上次状态恢复、退出时卸载；它只属于当前登录会话。

WebDAV 客户端默认单文件上限 50 MB。需要更大文件时，在 设置 → 文件共享 点「解锁上限」：
Windows 会弹一次 UAC，确认后程序自行写入注册表并重启 WebClient，随后自动重新挂载盘符；
不需要命令行。想退回默认值，用管理员 PowerShell 执行一次（改完重启 WebClient）：

```powershell
$k = [Microsoft.Win32.Registry]::LocalMachine.OpenSubKey(
  'SYSTEM\CurrentControlSet\Services\WebClient\Parameters', $true)
$k.SetValue('FileSizeLimitInBytes', 50000000, 'DWord')   # 默认值；解锁值是 4294967295
$k.Close(); Restart-Service WebClient -Force
```

需要管理员权限才能终止 Session 0 里的进程（例如 ollama / RAG）时，在 **设置 → 权限** 点
「以管理员身份重启」：Windows 弹一次 UAC，确认后 Mozunitor 以管理员权限重新启动；也可勾选
「启动时提权」，以后启动 Mozunitor 就自动弹 UAC。权限不足导致终止/重启失败时，结果里会直接提示
去「设置 → 权限」尝试提权。

文件共享的传输、协议与安全边界见 [SPEC-FILESHARE](docs/SPEC-FILESHARE.md)。

## 安卓客户端

`android/` 是手机端，Kotlin + Compose，单 `app` 模块（`com.mozunitor.app`），与桌面端共用一套接口：
面板发现、TOFU 指纹、只读/管理员会话、服务入口、操作与历史、设备桥与文件同步。

- **添加面板**：自动发现局域网内广播的节点（UDP 38090），点选即预填地址；首次连接按 TOFU 固定
  证书指纹，与面板「安全」页显示的一致才保存。
- **登录**：用户名必填，口令可留空——空口令进入只读会话（`scope=read`），写操作按钮禁用；口令
  正确才是管理员。会话 Cookie 只存在内存。
- **总览与服务入口**：查看分组服务状态；声明为 `link` 的入口可在应用内 WebView 打开（要求同主机
  HTTPS），也可按面板开关交给系统浏览器。
- **操作与历史**：停止 / 重启、自定义 op 表单、最近操作记录；锁冲突时显示服务端原话。
- **设备桥**：手机作为同步对端与桌面配对，用配对码换 `mozd_` 令牌；共享目录可选应用内部存储或
  SAF 目录；任务可暂停 / 继续 / 立即同步，冲突集中列在「同步」页；删除记忆来自桌面端归档索引，
  远端删掉的文件不会被反复推回。

构建需要 JDK 21 与 Android SDK 36：

```powershell
cd android
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --rerun-tasks
```

不要省略 `--rerun-tasks`：工程放在 `subst` 盘符上时，增量构建可能产出缺类的 dex。发布签名读取
`android/keystore.properties`（不入库），细节见 [android/README.md](android/README.md)。

验收脚本：`powershell -NoProfile -ExecutionPolicy Bypass -File tools\android_selftest.ps1`，
自动挑空闲盘符、跑单测与构建、打印 APK 大小与 SHA256。

客户端现状与验收记录在 [docs/android/STATUS.md](docs/android/STATUS.md)。

## 构建

**便携版 exe**（PyInstaller，需在 Windows 上执行）：

```powershell
python -m pip install pyinstaller
python tools\build.py
```

产物在仓库同级 `Mozunitor-build\dist\Mozunitor-<版本>.exe`，同目录的 `sha256.txt` 记录校验值；
图标、版本文件与 PyInstaller 的中间产物都在 `Mozunitor-build\` 下，不会写回源码树。

部署到本机生产目录：

```powershell
python tools\deploy.py --dry-run --prune   # 先看停实例、回滚点与归档清单
python tools\deploy.py --prune --start     # 停实例、保留回滚点、复制新 exe 并启动
```

部署目录默认 `Desktop\个人\Mozunitor-prod`（可用 `MOZU_DEPLOY_TARGET` 覆盖），保留当前
`Mozunitor.exe` 与一个 `Mozunitor-<旧版本>.exe` 回滚点，其余历史 exe 移入 `archive\`；
`VERSION.txt` 记录当前在跑的版本。exe 属性的 FileVersion 与面板「设置」标题都会显示版本，
启动日志第一行也带版本号。回滚：停掉进程，把对应版本的 exe 改名为 `Mozunitor.exe` 再启动。

完整发布流程见 `AGENTS.md`。

## 安全说明

- 默认只监听回环；回环也要认证（launch/管理员口令/本地 token）。
- 账号：用户名派生只读密钥、口令派生控制密钥；两者都只以派生值落盘，挑战应答上网，秘密不上网。
  用户名按秘密对待（不要用 `admin` 这类可猜词）。
- 网络访问必须显式开启 HTTPS 网络入口，来源受 CIDR 白名单限制，Public 网络拒绝开启。
- 管理员口令只存 scrypt 哈希；设备/节点 token 只存 SHA256；自签证书指纹可在安全页查看。
- 首次启动创建账号（用户名 + 口令）；之后可用用户名只读进入、用户名 + 口令完整控制。
- 被监控服务默认只读；唯一例外是 `settings`/`interface.advanced` 声明的白名单参数，写前确认并审计。
- mesh 隧道只绑 `127.0.0.1`，目标只限服务声明的回环地址；开隧道需要控制级凭据。
- 不要把 `.state/`、`logs/`、`services.json`（如含真实地址/凭据）提交到仓库。

## 目录

```
app.py                    托盘 + 内嵌窗口入口
monitor_server.py         后端：采集、HTTP API、访问控制（仅标准库）
static/                   前端（无构建，ES modules）
mozunitor/                安全/TLS/网络 listener/账号与 mesh 子模块；paths.py 统一程序/数据目录
tools/                    构建、部署、采集脚本、ops 脚本、校验器与安全自检
../Mozunitor-build/       构建产物与中间文件（仓库同级，不入库）
docs/SPEC.md              安全架构与不变量
docs/SPEC-1.2.md          1.2 节点互联与服务接入 SPEC
docs/SERVICE-INTERFACE.md 服务 interface 契约（Agent 接入用）
docs/MESH-TUNNEL.md       mesh 隧道使用与排查
services.example.json     配置模板（含 interface/mesh 示例）
android/                  安卓客户端（Kotlin + Compose，独立 Gradle 工程）
```

## 许可证

MIT，见 [LICENSE](LICENSE)。
