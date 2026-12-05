# SPEC-FILESHARE · 文件共享与映射

> 面向实现与验收：文件共享复用 1.2 的 mesh 隧道，不新增发现、认证或网络入口；本机用
> 一个 WebDAV 代理把远端共享目录映射成盘符，使任意 Win32 应用可以像普通目录一样选中。
> 阶段一交付共享、浏览与映射；阶段二交付双向同步。

## 1. 范围

| 阶段 | 内容 |
| --- | --- |
| 一 | 本机共享声明、远端共享浏览、单盘符映射（只读/读写）、顶栏按钮与文件共享窗口 |
| 二 | 本地目录 ↔ 远端共享目录的双向同步：冲突副本、删除传播、30 天归档 |

不在范围：块级增量同步、文件版本历史、符号链接/挂载点的共享、跨账号（不同口令）访问。

## 2. 传输：复用 mesh 隧道

- 保留服务 id `fileshare`。它不写进 `services.json`，不出现在 `/api/mesh/services` 的服务目录里，
  也不进隧道端口表。
- 服务端 `Handler._handle_mesh_tunnel` 先判断 `service == "fileshare"`：命中则在该 HTTP 升级连接上
  直接跑文件协议；其余服务的「查目录 → 连回环目标」逻辑不变，SSRF 边界不变。
- 消费端用 `mesh_client.open_tunnel(peer_url, token, "fileshare")` 建一条长连接，按请求复用；
  失败按 1 s / 2 s / 4 s 退避重连三次，之后该设备标记「不可达」。
- 鉴权沿用隧道：`/api/mesh/tunnel` 要求写权限（同口令）。服务端从 `self._auth` 得到 peer id，
  协议内不再传令牌；读级节点根本打不开隧道，因此看不到文件共享。
- 一条连接同一时刻只处理一个请求；浏览与映射按需建连，同步阶段最多并行两条。

### 2.1 协议 `mozf1`

请求与响应都是「一行 UTF-8 JSON 头 + 可选二进制体」，二进制体长度由头部的 `body` 字段声明。

```
→ {"v":1,"op":"read","share":"docs","path":"a/b.bin","offset":0,"len":65536}\n
← {"ok":true,"body":65536,"size":123456}\n
  <65536 字节>
```

| op | 参数 | 响应 |
| --- | --- | --- |
| `hello` | — | `{ok, node:{id,name}, version, fileshare:1}` |
| `shares` | — | `{ok, shares:[{id,name,access}]}` |
| `list` | `share, path` | `{ok, entries:[{name,dir,size,mtime_ns}]}`，按名称排序，一次最多 5000 条 |
| `stat` | `share, path` | `{ok, entry:{...}}` |
| `read` | `share, path, offset, len` | 头部 `{ok, body, eof, size}` + 二进制体 |
| `write` | `share, path, offset, size` | 二进制体随请求；`{ok, size}`；写临时文件后原子替换 |
| `mkdir` | `share, path` | `{ok}` |
| `move` | `share, path, to` | `{ok}` |
| `delete` | `share, path` | `{ok}` |
| `hash` | `share, path` | `{ok, sha256, size}`（阶段二） |
| `manifest` | `share, path, limit` | `{ok, entries:[{path,dir,size,mtime_ns}], truncated}`；递归清单，默认 2 万条（旧接口） |
| `manifest_sig` | `share, path` | `{ok, sig, count, root, root_mode?}`；服务端快照签名，30 s 缓存，写/删/移动即时失效；`root` 为接收根指纹，`root_mode` 为 `carry`/`fresh`（无切根历史时省略） |
| `manifest_page` | `share, path, sig?, cursor, limit` | `{ok, entries, sig, next}`；分页读取快照，`next=0` 结束，翻页期间变更返回 `reset` |
| `part` | `share, path` | `{ok, offset}`；`<path>.mozu-part` 已有字节数，用于断点续传 |
| `tombstones` | `share, since?, cursor?, limit?` | `{ok, entries:[{path, at, size}], next, total}`；共享归档索引去重后的删除记录，`next=0` 结束 |
| `sync_pause` | — | `{ok, paused}`；查询请求方节点是否被目标节点暂停（节点对暂停，1.3.16） |

错误统一为 `{ok:false, code, error}`：`E_AUTH`、`E_NOSHARE`、`E_NOTFOUND`、`E_TRAVERSAL`、
`E_READONLY`、`E_IO`、`E_LIMIT`、`E_OP`。

- `path` 一律相对共享根、`/` 分隔的 UTF-8；服务端拒绝 `..`、盘符、反斜杠、空段与 NUL。
- `read` 的 `len` 上限 1 MiB；`write` 超过 64 MiB 时分段，偏移由调用方维护。
- 断连即失败，不自动重放写请求（避免重复写）；由上层重试整个文件。

## 3. 服务端共享声明

`.state/fileshare/shares.json`（真实配置，不入库）：

```jsonc
{"version": 1, "shares": [
  {"id": "f3a1c2", "name": "文档", "path": "D:\\Docs",
   "access": "write", "enabled": true}
]}
```

- `id` 为 6 位 hex；`name` 1–32 字符；`access` 为 `read` 或 `write`。
- 路径校验：绝对路径、存在且是目录；拒绝盘根、exe 所在目录、`.state` 及其子目录；
  `realpath` 后必须仍在声明根内；从根到叶逐级检查 `FILE_ATTRIBUTE_REPARSE_POINT`；
  两条共享的根互不包含。
- 写回走原子替换（临时文件 + `os.replace`），并记审计 `fileshare_share_add/update/remove`。
- 删除共享只影响声明，不动用户文件。
- 共享列表只对能打开隧道的节点可见；不可用共享（路径不存在）在列表里标 `error`，读写返回 `E_IO`。

## 4. 本机 WebDAV 代理与盘符

### 4.1 端点

- 只监听 `127.0.0.1:<port>`；端口默认 38101，被占用则顺延，落 `.state/fileshare/webdav.json`。
- 根路径带 128 位随机令牌：`http://127.0.0.1:<port>/r/<token>/`。令牌启动时生成并持久化，
  不使用账号口令、不发 Cookie。端点是回环、单用户资源：同用户进程本来就能访问映射盘，
  其他用户拿不到令牌；跨机不可达。
- 虚拟树按需组装，不落地成本地目录：

```
/r/<token>/                     设备列表（所有已认证节点）
/r/<token>/<peer>/              该设备可访问的共享目录
/r/<token>/<peer>/<share>/...   目录与文件
```

### 4.2 方法与语义

| WebDAV | 行为 |
| --- | --- |
| `OPTIONS` | `DAV: 1, 2`；`Allow` 含完整方法集 |
| `PROPFIND` depth 0/1 | 根/设备节点由内存清单生成；共享内部转隧道 `list`；目录 href 以 `/` 结尾 |
| `GET` / `HEAD` | 转 `read`，支持单段 `Range`，回 `206` 与 `Content-Range` |
| `PUT` | 收 `Content-Length` 或 `Transfer-Encoding: chunked` 的完整 body，写临时文件后转 `write` |
| `DELETE` | 转 `delete` |
| `MKCOL` | 转 `mkdir` |
| `MOVE` | `Destination` 解析出目标路径，转 `move`；跨设备拒绝 `502` |
| `LOCK` / `UNLOCK` | 返回一次性假锁令牌；不持久化（单用户、WebDAV 只用于写入前的握手） |
| `PROPPATCH` | 回空 `207`；属性不持久化 |

- 读写权限：`access=read` 的共享、或挂载时选了只读 → 写方法一律 `403`，不依赖前端置灰。
- 离线设备：`PROPFIND`/`GET` 返回 `502`，资源管理器显示网络错误；设备恢复后下一次请求自动可用。
- 路径安全：URL 先做百分号解码与 UTF-8 校验，再按第 3 节规则校验；任何越界返回 404，不泄露真实路径。

### 4.3 盘符管理

- 单盘符：根下每台设备一个文件夹，设备下是其共享目录。添加映射时由用户指定盘符
  （默认建议 `Z:`，被占用就提示换一个），记在 `.state/fileshare/mount.json`。
- 挂载：`net use <letter>: \\127.0.0.1@<port>\DavWWWRoot\r\<token>`（匿名，无需凭据）。
- 启动时校验：端口或令牌变化、或 `net use` 列表里已无该盘符 → 先 `net use /delete` 再重挂；
  状态与端口一致则不动。
- 卸载：`net use <letter>: /delete /y`，清状态；失败如实上报 `net use` 原文。
- 环境限制：盘符属于当前用户的登录会话。托盘形态满足；若 Mozunitor 由计划任务在非交互会话运行，
  盘符不会出现在资源管理器，文档需提示。

## 5. 面板 API

全部走现有安全管线（写权限、CSRF、审计），只返回共享与目录元数据，不返回绝对路径。

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/fileshare/state` | GET | 本机共享（含绝对路径，仅本机 UI 可见）、挂载状态、peer 在线与远端共享列表 |
| `/api/fileshare/share` | POST | `add` / `update` / `remove`，参数 id/name/path/access/enabled/archive_days/snapshot_hours/snapshot_keep |
| `/api/fileshare/mount` | POST | `letter`，创建盘符映射 |
| `/api/fileshare/unmount` | POST | 删除盘符映射 |
| `/api/fileshare/limit` | GET / POST | 读取单文件上限；POST 经 UAC 提权写入并重启 WebClient，随后重挂盘符 |
| `/api/fileshare/sync` | GET / POST | 读取同步任务与进度；POST 做 `add/update/remove/run`（`run` 异步触发；已暂停的任务返回 400，不产生传输） |
| `/api/fileshare/snapshot` | GET / POST | GET 列快照；POST `create/remove/plan/restore`（restore 需带确认后的 paths） |
| `/api/fileshare/conflicts` | GET | 扫描本机共享与同步目录，列出 `*.conflict-*` 副本与当前文件元数据（附扫描根、`total`、`truncated`） |
| `/api/fileshare/conflict` | GET | 单个冲突副本详情：大小/时间/类型与文本 unified diff（二进制或超限给说明） |
| `/api/fileshare/conflict` | POST | `{root, path, op}`：`keep_current` 删除副本、`use_copy` 用副本覆盖当前（当前先归档）；审计 `fileshare_conflict` |

`/api/fileshare/state` 的响应：

```jsonc
{
  "shares": [{"id": "f3a1c2", "name": "文档", "path": "D:\\Docs",
              "access": "write", "enabled": true,
              "archive_days": 30, "snapshot_hours": 24, "snapshot_keep": 7,
              "error": ""}],
  "peers": [{"id": "m1kbox-pc", "name": "M1K", "online": true,
             "last_ok_at": 1730000000, "fileshare": true,
             "shares": [{"id": "f3a1c2", "name": "文档", "access": "write"}]}],
  "mount": {"letter": "Z", "mounted": true, "port": 38101, "error": ""},
  "limit": {"limit": 50000000, "default": 50000000, "unlocked": false, "admin": false},
  "sync": {"tasks": [{"id": "a1b2c3", "name": "文档同步", "local_path": "D:\\Docs",
             "peer_id": "node-a", "share_id": "f3a1c2", "mode": "both",
             "state": "waiting", "waiting_reason": "对端离线", "next_try": 1730000000,
             "resume": 0, "attempts": 0, "error": "",
             "progress": {"running": false, "phase": "", "done": 0, "total": 0,
                          "bytes": 0, "speed_bps": 0}}]}
}
```

远端共享列表由后端经隧道拉取并缓存 5 s；拉取失败时该 peer 的 `shares` 保留上一次结果并置 `online=false`。

目录选择由 pywebview 的 `js_api.choose_folder()` 提供，不走 HTTP 路由；浏览器访问时前端回退为文本输入。

审计事件：`fileshare_share_add/update/remove`、`fileshare_mount/unmount`、`fileshare_peer_denied`。

## 6. 前端

- 顶栏顺序 `[时间] [文件共享] [刷新] [设置]`：`.status-stamp` 去掉 `margin-left:auto`，由新按钮承接；
  窄屏下时间隐藏，按钮保留。
- `#fileshare` 模态（与设置/添加设备同一套结构，约 1000×640，内部滚动）：
  - 顶部：盘符状态（已挂载 `Z:` / 未挂载）、挂载/卸载、最近错误。
  - 左列：本机共享卡片（名称、相对显示路径、只读/读写、启用开关、编辑/删除）；底部「＋ 添加共享目录」。
  - 右列：设备卡片（绿色=可达，红色=不可达并显示最后一次成功时间），展开列出远端共享目录
    （名称 + 只读/读写）；不可达设备保留上次列表并标灰；没有文件共享的旧节点标「不支持文件共享」。
  - 只读会话：所有写按钮禁用并提示原因。
  - 空状态：未创建账号、无共享、无在线设备分别给文案。
- 「同步任务」区块在窗口底部：每行显示名称、本地目录（title 全路径）、`对端 · 共享`、模式徽标、
  运行中/空闲/错误与最近成功时间、`done/total 文件 · 字节 · 速率`（运行中带进度条），以及
  「立即同步 / 暂停·继续 / 排除 / 删除」；远端共享行有「同步…」入口，选本地目录与模式后创建任务。
- 添加流程：选择目录（原生对话框，回退文本输入并校验）→ 名称 → 权限 → 保存。
- 刷新：窗口打开时 5 s 轮询 `/api/fileshare/state`，关闭即停；单次挂载/卸载后立即刷新。

## 7. 同步（阶段二，已实现）

- 同步任务 = 本机目录 ↔ 一个远端共享目录；同一本机目录只能进一个任务。任务存
  `.state/fileshare/sync.json`，字段：id（6 位 hex）、name、local_path、peer_id/peer_name、
  share_id/share_name、remote_path（共享内相对子目录）、mode（`both` 双向 / `pull` 只拉取）、
  ignore（按任务的排除规则，`fnmatch` 通配，每行一条）、
  enabled、created_at、last_run/last_ok、error、stats（files/bytes_in/bytes_out/conflicts/deletes）。
- 引擎后台每 2 s 巡检：enabled、peer 在线、距上次运行 ≥ 间隔的任务执行；间隔按规模自适应（≤5000 文件 5 s、
  ≤5 万 30 s、更大 60 s）；同一任务用 claim 集合防并发。
- 每个任务一份 base 快照 `.state/fileshare/sync/<id>.json`（`path → {hash, size, mtime_ns}`）。
- 本地扫描递归跳过符号链接/重解析点、`*.mozu-part` 与 `.sync` 元数据目录（Resilio 等），只收元数据；远端先拉 `manifest_sig`（签名不变就复用内存清单），
  变了才用 `manifest_page` 分页拉全（entries 相对 `remote_path`）。`ignore` 规则在扫描与计划两处生效，
  命中目录整棵剪枝；命中路径不参与比较，base 里的旧记录保留，取消排除后继续按三方比较生效。
- 首同步懒哈希：`prev` 为空且两侧 size+mtime 相同直接 adopt，不读内容；size 相同但 mtime 不同才本地/远端各算一次
  SHA-256；有 base 时只有变化侧才哈希。传输时顺流算 SHA-256 回写 base，不额外读一遍。
- 三方比较：
  - 只有一侧变化 → 推送/拉取；
  - 两侧都变且 hash 不同 → 新者保留原名，旧者存为 `原名.conflict-<节点名>-YYYYMMDD-HHMMSS.ext`；
  - 一侧删除、另一侧未变 → 删除传播；
  - 一侧删除、另一侧修改 → 保留修改并写回被删一侧，记一次 conflict；
  - 远端删除、本地有、base 无记录（从未同步成功）→ 查共享端删除记忆：本地 mtime 不晚于删除时间且
    size 相同，按远端删除处理（本地归档后删除）；本地在那之后改过则推送并记一次 conflict；
    没有删除记忆才当作新文件推送。
- 删除记忆来自共享级归档索引（见 §7.2 的 `tombstones`）：每条 `{path, at, size}`，同一路径取最近
  一次；同步端每轮按 `since` 增量分页拉取，只在「远端已不存在且 base 无记录」的路径上使用，所以
  覆盖写产生的归档条目不会误伤。归档被 `archive_days` 清掉后，对应删除记忆一并失效。
- 接收根指纹 `root` 随 `manifest_sig` 返回：内部存储固定 `internal`，SAF 取 treeUri 的 SHA-256 前
  16 位小写十六进制。任务把上一轮的 `root` 记在任务行 `remote_root`（不写 base 快照）。只有两轮
  `root` 都非空且不同才改写本轮的 `delete_local`：`root_mode=carry` 且任务可写时改为重推；
  `fresh`、`root_mode` 缺失、未知值或只拉取任务改为 `stale`，把路径记入任务行 `stale`，后续轮次
  跳过该路径，既不删本地也不再推送；远端出现同名文件时自动解冻。再次切根且选择 `carry` 时清空
  `stale`。`root` 缺失、首轮建立基线、`root` 未变时计划与旧版完全一致。
- 写入统一「临时文件 + `os.replace`」；目标带只读位时先清位再替换/删除（同步端与共享端协议
  `write`/`move`/`delete` 都做；Windows 只读文件会让 `os.replace`/`os.remove` 报 `WinError 5`）。
  本地按远端 mtime 保留；推送后远端无法设 mtime，取回远端
  mtime 对齐本地，保证两侧增量快路径命中。
- 读取本地文件（哈希与上传）用共享读句柄：Windows 下 `FILE_SHARE_READ|WRITE|DELETE`，其它应用
  可以同时改名、删除或写入，不再整段传输期间独占文件；POSIX 无强制锁，直接打开。拉取替换或删除
  撞上 `WinError 32/33`、`EBUSY`、`ETXTBSY` 时按文件退避 15/30/60/120/300 s，保留分片，不计失败。
  服务端读/哈希遇到共享冲突回 `E_BUSY`（不是 `E_IO`），同步端同样按占用退避。
- 删除前把被删内容复制进 `.state/fileshare/archive/<task>/<YYYY-MM-DD>/`，保留 30 天并在启动时清理。
  删除路径的共享端归档优先用同卷硬链接，归档时间写边车 `.mozu-at`，不改原文件 mtime；
  跨卷或链接失败回退复制。
- 共享端归档 `.state/fileshare/archive/<共享>/<YYYY-MM-DD>/` 同时充当删除记忆：协议 `tombstones`
  读索引、按 `(path, at)` 去重分页返回，归档写入后立即失效 20 s 缓存；只读共享也可查询。
  它不区分「用户删除」与「同步覆盖」，由调用方只对远端已不存在的路径使用来兜底。
- 只拉取（`mode=pull` 或远端只读）：以远端为准覆盖本地，不上传、不删除远端；远端删除仍传播到本地
  并归档；本地删除在该模式下不处理。切根选 `carry` 时无法上传，改为 `stale`：本地文件保留，不会被上传。
- 冲突查看：「冲突副本」面板扫描共享与同步目录里的 `*.conflict-*`，按扫描根分组、按时间倒序，
  支持搜索与「文本/二进制/当前文件缺失」筛选；任务行的冲突数改为本机现存副本数（不再是累计统计）。
  点行按需请求 `/api/fileshare/conflict`，文本文件给带新旧行号的着色 diff，二进制或超过 2 MB 只给说明。
  行内 `keep_current` 删除副本（副本先归档），`use_copy` 用副本覆盖当前文件（当前文件先归档、清只读位，
  再原子替换）；两个动作都走 `POST /api/fileshare/conflict` 并写 `fileshare_conflict` 审计。
  面板打开时每 10 秒刷新，关闭即停。
- 进度：阶段（scan/pull/push/delete）、done/total、累计字节、粗略速率，随 `/api/fileshare/state`
  的 `sync.tasks[].progress` 上报；`/api/fileshare/sync` 另有 GET 与 `add/update/remove/run`。

### 7.1 断点续传与异常交互

- 上传：服务端保留 `<文件>.mozu-part`，协议 `part` 返回已收字节；续传状态落
  `.state/fileshare/xfer/<任务>.json`（方向、offset、size、mtime_ns、sha256、attempts、at），
  进程重启后按记录与实际分片续传；本地 size+sha256 或远端 size+mtime 对不上就截断从头，不拼接错内容。
- 下载：本地 `.mozu-part` 续传，完成后原子替换并按远端 mtime 落盘。
- 任务状态机：`idle / scanning / transferring / waiting / retrying / paused / error`。
- 对端离线、`client_factory` 连接失败、`E_CONN` 都归为 `waiting`：不写 error，退避 5/30/120/600 s
  （任务级 `next_try`），上线自动继续；`run_now` 绕过退避，但对已暂停（`enabled=false`）的任务返回
  400「任务已暂停，请先继续同步」，不会产生传输。
- 单文件失败 → `retrying`（`attempts` 累加，最多 5 次后 `error`，但保留进度与分片，下一轮仍会入队）。
- 本地文件被其它应用占用（WinError 32/33、`EBUSY`、`ETXTBSY`）单独走按文件退避
  15/30/60/120/300 s，保留分片，不计 `attempts`；连续 5 次仍占用才按普通失败处理。
- 暂停粒度是节点对：暂停任务时把该任务的对端写进 `.state/fileshare/sync_pause.json`
  （`{"version":1,"peers":{<peer_id>:{"paused":true,"at":...}}}`），同一对端的其它任务也随后失效。
  对端每轮开始与传输中每 5 s 用 `sync_pause` 查询，命中即把任务置 `waiting`（原因「对端已暂停同步」，
  15 s 后重试）；本地扫描每 256 个目录、远端清单每页也检查本机暂停开关，避免大目录扫描期间停不下来。
  恢复时删除该 peer 的注册项，两侧任务自动续传。旧版本或设备通道不支持该 op 时按
  未暂停处理，不阻塞同步。

### 7.2 共享级快照与归档

- 共享目录创建/编辑时配置：`archive_days`（归档保留天数，0=不归档）、`snapshot_hours`
  （快照频率，0=关闭）、`snapshot_keep`（保留份数）。默认 30 天 / 24 小时 / 7 份。
- 快照落 `.state/fileshare/snapshots/<共享>/<YYYYMMDD-HHMMSS>/`；与上一份快照同路径且
  size+mtime 相同的文件用硬链接，其余复制；跳过符号链接/重解析点与 `*.mozu-part`；
  剩余空间 < 2 GB 或 < 5% 时跳过快照并提示。
- 归档落 `.state/fileshare/archive/<共享>/<YYYY-MM-DD>/<相对路径>`；协议层在删除、覆盖写、
  MOVE 覆盖已有目标前回调归档；按 `archive_days` 清理（0=不保留归档）。删除路径优先用同卷硬链接，
  归档时间写边车 `.mozu-at`，`tombstones` 与清理都读边车时间；跨卷或链接失败回退复制。
- 安全恢复：`plan` 返回完整名单（restore=目标缺失，overwrite=内容不同，skip=相同）与 `extra`
  （快照之后新增、不会被删除）；`restore` 只接受确认后的 paths，覆盖前先归档当前内容。
- 调度：后台每 300 s 巡检每个共享，按 `snapshot_hours` 决定是否建快照，并按 `snapshot_keep`、
  `archive_days` 清理。快照统计（文件数/字节）在列举时遍历快照树，不写 sidecar。

### 7.3 设备通道（Android 客户端）

- 手机不跑 WebDAV：桌面把「这台设备的同步任务要做的事」包装成 op，经 `POST /api/device/channel`
  长轮询交给手机执行（25 s hold，返回 `network`/`write`/`json` 语义），手机执行完在同一请求里回报。
  op 集与 `mozf1` 协议见本文 §2.1；手机侧白名单外的 op 一律 `E_OP`。
- 删除记忆：手机执行 `tombstones`（请求 `share`/`since`/`cursor`/`limit`，响应
  `{entries:[{path,at,size}], next, total}`，按路径小写排序、`next=0` 结束），把本机删除过的文件
  与「清单快照里消失的文件」交给桌面；桌面只对「远端没有、本地有、base 无记录」的路径按
  `at`/`size` 判定跟删或推送，子目录任务按 `remote_path` 拼接后取墓碑。没有记忆时回空页而不是 `E_OP`——后者会让桌面把设备缓存为不支持。
  墓碑存应用私有目录，保留 30 天、上限 20 万条，切根清空；快照按清单请求的目录分开记录，
  墓碑路径恒为共享根相对（子目录清单消失的条目带目录前缀），与 `delete` 记下的路径同一域；
  同一目录里消失条数超过 `max(20, 上轮总数 / 2)` 时判为后端不可读，
  本轮不写墓碑、不更新快照。
- 桌面侧 `DeviceFileshareClient` 与 `FileshareClient` 方法集相同，`SyncEngine` 的算法不改：
  只是把文件操作换成一个经通道往返的客户端（`mozunitor/fileshare/device_channel.py`）。
  `tombstones` 由手机实现；`sync_pause` 在设备通道上暂回 `E_OP`，桌面按未暂停降级。
  Android 侧的文件句柄、占用退避、硬链接归档与暂停对齐见 `docs/android/FILESHARE-CONTRACT.md`。
- 通道传输的是分片而非整文件：单次结果 512 KiB 分片，通道请求体上限 **2 MiB**，其余 POST 端点仍是
  **64 KiB**（`monitor_server.py` 的 `do_POST` 按路径取上限）。
- 设备作用域 API（只挂 network 入口，`Authorization: Bearer mozd_...`）：
  `GET /api/device/sync`（本设备的同步任务与进度）、`POST /api/device/sync`
  （`{"op":"pause"|"resume"|"run","id":...}`）、`GET /api/device/conflicts`（本设备的冲突副本）。
  归属判据是任务 `peer_id == 令牌设备 id`；非本设备任务与不存在任务回同一个 404；
  拒绝路径写 `device_sync_denied` 审计；`conflicts` 每设备 2 s 限流（超限 429 + `Retry-After`）。
- 已知限制：设备 API 的 409 判定非原子、任务被删的竞态会回 400、同目录多任务会产生重复冲突条目、
  冲突副本文件名里的设备名是副本生成时那一侧的名字。详见 `docs/android/DEVICE_API.md`。

## 8. 兼容

- 1.2.x 节点收到 `fileshare` 隧道请求返回 404：表现为「该设备无文件共享」，不影响既有服务隧道。
- 新节点通过 `hello` 的 `fileshare:1` 判断对端是否支持；不支持则设备卡片标灰，不发起请求。
- `services.json`、既有 mesh 目录、端口表均不变。

## 9. 已知限制

- WebDAV 重定向器单文件上限由 `HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters\FileSizeLimitInBytes`
  控制，默认 50,000,000 字节。设置页提供「解锁上限」：程序用 `ShellExecuteW("runas")` 拉起自己的
  临时子进程（`--webdav-limit-unlock`），由用户在 UAC 弹窗确认后写入 4 GiB−1 并重启 WebClient，
  父进程只读状态文件、不要求用户敲命令。子进程只接受状态目录下的固定状态路径与固定目标值，
  不能当作任意写入口。解锁会断开已有 WebDAV 映射，完成后自动重挂；未解锁时超过 50 MB 的文件
  读写报 `The file size exceeds the limit allowed`。
- 大目录列举受 WebDAV 重定向器性能限制；列举仍走隧道单请求，不会预取整棵树。
- 端点是匿名回环：依赖随机令牌与「同用户」信任边界，不做跨用户隔离。
- 盘符只在交互会话可见；服务会话/非交互计划任务下不可见。
- 仅同一账号（同口令）节点可访问文件；不同用户名节点看不到文件共享。
- 快照用硬链接去重：若共享里的文件被就地修改（不换 inode），旧快照会跟着变；同步引擎与多数
  编辑器走「临时文件 + 替换」，不受影响。需要严格时间点时不要依赖硬链接去重。
- 快照列举按需遍历快照树统计文件数/字节，十万级文件 × 多份快照的共享在巡检时会有秒级 stat 开销。
- 退避计数只在内存里（`next_try` 持久化）；进程重启后从 5 s 档重新开始。冲突副本的改名/复制
  仍从头传输，不续传。
- 旧 `manifest` 单次上限 2 万条；引擎走 `manifest_page` 分页，不再受该限制。

## 10. 验收

- `tools/fileshare_selftest.py`：两实例 A/B；B 共享临时目录，A 经隧道 `shares/list/read/write/mkdir/move/delete`；
  路径穿越、只读写入、越界 share、断线重连全部拒绝或恢复。
- `tools/fileshare_webdav_selftest.py`：拉起代理指向一个假 peer，验证 PROPFIND/GET/PUT/DELETE/MKCOL/MOVE/
  Range/LOCK、只读 403、离线 502、令牌错误 404；不依赖真实盘符。
- `tools/ui_fileshare_check.py`：顶栏按钮、窗口打开、添加共享（文本路径回退）、设备绿/红、展开远端目录、
  只读会话禁用、1280×720 无横向溢出。
- 手工验收：资源管理器与 Word/记事本通过 `Z:` 打开、保存远端文件；断网后报错、恢复后可用；
  卸载后盘符消失。

## 11. 实测记录（2026-11-17，本机）

| 项目 | 结果 |
| --- | --- |
| 回环 WebDAV 挂载 `net use Z: \\127.0.0.1@<端口>\DavWWWRoot` | 成功；`net use` 列表里的远端会省略 `DavWWWRoot`（显示为 `@端口\r\<token>`），挂载判定同时接受两种形态 |
| PROPFIND / GET / PUT / MKCOL / MOVE / DELETE / LOCK | 全部由最小服务器验证通过；`net use` 匿名端点无需凭据 |
| Digest + 大文件写入 | 不采用：重定向器在新连接上不重试认证，60 MB `PUT` 直接失败；补齐重试需双倍传输 |
| `FileSizeLimitInBytes` 默认 50,000,000 | 超限读取报 `The file size exceeds the limit allowed and cannot be saved`；服务端省略长度不能绕过 |
| 改为 4 GiB−1 并重启 WebClient | 60 MB 读 1.36 s（约 46 MB/s）、写 1.55 s（约 40 MB/s） |
| 设置页「解锁上限」 | 子进程参数解析、状态文件回写、非管理员拒绝、状态路径白名单已单测；UAC 确认后调用同一 `apply_limit()`（写入与重启已由管理员脚本实测） |
| 阶段二同步（双实例真实隧道） | 本地上传、远端拉取、本地删除传播、双侧修改生成 `conflict.conflict-<节点名>-<时间>.txt`、删除任务均通过；引擎单测 71 项（冲突/归档/只拉取/离线/续传）与 UI 67 项通过 |
| 共享级快照/恢复（双实例真实隧道） | 创建快照 → 改文件 → plan（overwrite 1 / skip 1 / extra 1）→ 安全恢复旧内容、新增文件保留；覆盖前写入共享归档（archived=1） |
| 断点续传 | 故障注入：上传/下载中断后按实际分片偏移续传且内容一致；校验不一致从头重传；连续 5 次失败转 error，恢复后回 idle |
| 离线状态机 | 对端停止后任务 `waiting`、error 为空、`next_try` 递增；重启或 `run_now` 后自动追平 |
| 双实例真实盘符 | 挂载某设备后 `Z:\` 列出设备目录，读文件、写文件（写入落到提供方共享目录）、进入子目录均正常；卸载后盘符消失 |
| 盘符只在交互会话 | `net use` 创建的映射属于当前用户会话；非交互计划任务下不可见（部署需注意） |
