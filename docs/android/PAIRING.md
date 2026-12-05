# Android 设备配对与本地文件桥

手机作为文件提供方：在面板里配对一次，拿一枚绑定设备的 `mozd_` 令牌；之后手机主动长轮询 `/api/device/channel`，领取桌面下发的 mozf1 op，在应用私有目录里执行并分片回报。手机不监听端口，也不接受入站连接。

## 配对前提

- 面板已固定 TLS 指纹（`PanelConfig.certSha256`）。配对复用固定连接，不再做一次 TOFU；没有指纹的面板直接拒绝配对。
- 手机不登录管理面、不保存管理员口令。配对码由管理员在桌面侧生成：文件共享页「配对设备」区块的「生成配对码」，显示配对码、面板地址与证书指纹；有效期 5 分钟、一次性使用。
- 面板地址走 `PanelUrl` 的根路径规则。`pair/start` 要求 admin 会话与 CSRF，只由桌面调用；`pair/complete` 在服务端声明为 `listener=network`、不需要会话，手机从网络入口调用，body 只带 `code`、`name`、`fingerprint`、`device_key`。

## 配对流程

| 步骤 | 请求 | 使用的响应字段 |
| --- | --- | --- |
| 完成 | `POST /api/pair/complete`，`{"code","name","fingerprint","device_key"}` | `device.id`、`device.name`、`token` |

`PairingClient` 用固定指纹新建一条无 Cookie 的短连接，完成配对后即丢弃。

- 配对码先去掉首尾空白；空码不发请求，直接提示「配对失败：请输入配对码」。
- 配对码由服务端一次性签发，过期或重复使用返回 403（「配对码不正确或已过期」）；请求过频返回 429。两者都带步骤前缀显示。
- 服务端返回的证书必须与本地固定指纹一致；握手阶段发现不一致时按 `PinMismatch` 中止，界面显示「配对失败：服务器证书指纹不匹配，连接已阻断」，不会重试。
- `fingerprint` 填本地固定值，服务端据此记录设备。响应必须 `ok`、`token` 以 `mozd_` 开头、`device.id` 以 `dev_` 开头，否则按服务端错误处理。
- 设备名去空白，空值回落到「Android 设备」。
- 成功后先把 `DeviceCredentials` 写入令牌存储，再启动通道；界面提示「配对成功，设备令牌已加密保存」（Keystore 不可用时提示只能保存在内存中）。

## 设备身份

- `device_key` 是手机首次配对时生成的 32 位十六进制串，存在普通 `SharedPreferences`（文件名 `mozunitor_device_key`）；之后每次配对沿用同一个值。它不是秘密，也不是认证凭据。
- 服务端把 `device_key` 截到 64 位、只接受 `[A-Za-z0-9_-]`，非法字符按空串处理。同一 `device_key` 命中未吊销记录时复用该 `dev_…`：更新令牌哈希、设备名、scope、`last_seen` 与 `rotated`，id 不变，令牌照旧每次轮换；命中多条取 `created` 最大的一条。没有 `device_key` 或值为空时每次配对新建设备记录，行为与旧客户端一致。
- `device_key` 只存在于服务端设备记录与配对请求里，`GET /api/devices` 与配对响应都不返回它。
- 老任务不迁移：历史任务的 `peer_id` 不会自动改绑到复用的设备 id，需要在桌面重建任务。
- 同一台手机重装 App 会丢掉 `device_key`，重新配对得到新的设备 id，这是预期行为。

## 设备令牌

- 形态 `mozd_…`，与 `dev_…` 设备 id 绑定；只放在 `Authorization: Bearer` 请求头。
- `DeviceTokenStore` 使用 `EncryptedSharedPreferences`（文件名 `mozunitor_device_tokens`）与 `MasterKey`（AES256_GCM），键为 `device:<panelId>:<deviceId>`，值为序列化后的 `DeviceCredentials`（面板 id/名称、地址、固定指纹、设备 id/名称、令牌、创建时间）。
- Keystore 不可用、读取或写入抛异常时退化为进程内存储（`isPersistent == false`），之后仍可从内存保存与读取；界面显示「本机 Keystore 不可用，令牌只能保存在内存中，重启后需要重新配对」。
- 令牌失效会实时反映到配对页：`DeviceTokenStore.version` 在保存、移除或降级后自增，配对页订阅它并重读列表，停掉仍在用它的通道。通道因 401 或 403 且 `code=E_DEVICE` 终止时，`DeviceBridge` 在 IO 线程删除该设备的本地令牌（同一通道只删一次），并把被拒凭据记入进程内的 `rejected` 事件；配对页据此保留一张「设备令牌已失效，请重新配对」的卡片、只留「忘记」，重新配对或点击「忘记」后清除。该事件在令牌删除后仍保留，配对页之后才打开也能显示。其它 403 只进入重试、不删令牌；网络错误、429、409 重连与证书错误同样不删令牌。
- 界面只显示令牌前 4 位（`tokenPreview`，即 `mozd…`），完整令牌不进入界面、日志、错误消息或通道状态。
- 「忘记」只删除本机记录并停止对应通道。服务端令牌仍然有效，需要在面板侧通过 `POST /api/devices/revoke`（`{"id": "dev_…"}`，设备列表见 `GET /api/devices`）吊销；吊销后通道收到 401 或 403 `E_DEVICE` 转入「已阻断」（`FAILED`），重新配对才能恢复。

## 通道客户端

`DeviceBridge` 由 `AppContainer` 持有，进程内只有一个实例：

- 用固定指纹重建 `OkHttpClient`（无 Cookie），读超时 40 秒，覆盖服务端 25 秒 hold。
- 每条连接生成一个 `ch-` 加 16 位十六进制的通道 id；重连换新 id。
- 接收根默认是应用私有目录 `filesDir/bridge`；用户可在设置页把接收根换成 SAF 目录，未选择或授权失效时回落到默认目录。创建失败直接置为 FAILED，不启动任务。
- `start` 先停旧任务（同一设备且任务仍在时为空操作）；旧任务晚到的状态通过 `channelClient === client` 判断后丢弃。
- `stop` 取消协程作用域并清空活动设备，重复调用幂等；客户端在 `finally` 里用 `NonCancellable` 发一次 `{"close": true}`。
- 进程启动时 `restore()` 从令牌存储取最近一台设备并自动开通道；配对页进入时若没有活动通道也会启动一次，避免重启后共享要人工点一次。

请求形态与 `docs/android/CHANNEL.md` 一致：

| 形态 | 请求体 | 响应 |
| --- | --- | --- |
| 领取 | `{"channel","wait":25,"device_id"}` | `{"op":{…}}` 或 `{}` |
| 回报 | `{"result":{…}}` | `{"ok":true}` |
| 关闭 | `{"close":true,"channel"}` | `{"ok":true}` |

- 单次请求体上限 2 MiB；`wait` 夹在 0–25 秒。
- 结果数据按 512 KiB 切片，首片带 `payload`，各片 `total` 相同，末片 `final: true`；单条结果累计不超过 32 MiB，`payload` 不超过 512 KiB。
- 无数据的成功结果只发一帧 `total: 0`、`final: true`。
- 失败结果发一帧 `ok: false` + `error:{code,message}`，不带 `data`，`total: 0`、`final: true`。

状态机在界面上的阶段对应 `ChannelPhase`：空闲（`IDLE`）、启动中（`STARTING`）、等待任务（`POLLING`）、执行任务（`WORKING`）、重试中（`RETRYING`）、已阻断（`FAILED`）、已停止（`STOPPED`）。状态里只累计轮询次数、执行次数、最近方法与耗时；`lastError` 截断到 200 字符显示。

### 退避与终止

| 情况 | 处理 |
| --- | --- |
| 网络异常 | 换通道，退避从 1 秒翻倍到 30 秒 |
| 429 | 按服务端 `Retry-After` 等待，范围 1–600 秒 |
| 409 `E_RECONNECT` | 换通道，200 毫秒后重试 |
| 409 `E_NOOP` | 500 毫秒后继续领取 |
| 200 但响应形状非法 | 500 毫秒后重试 |
| 其它 4xx/5xx | 按指数退避重试 |
| TLS 指纹不匹配 | 停止循环，阶段置为「已阻断」，不重试 |
| 401 或 403 `E_DEVICE` | 停止循环，删除本地令牌，阶段置为「已阻断」（`FAILED`） |
| 其它 403 | 记录错误，阶段「重试中」（`RETRYING`），退避 1 秒后继续，不删令牌 |
| 回报网络异常 | 最多重试 2 次（200/400 毫秒），仍失败则丢弃该 op 的剩余分片 |
| 回报 400/409/413 | 丢弃剩余分片，不重发同一片 |
| 回报 401 或 403 `E_DEVICE` | 停止循环并删除本地令牌 |
| 回报其它 403 | 记录错误，丢弃该 op 剩余分片，退避 1 秒后继续轮询，不删令牌 |

## 本地 op 白名单

方法按 mozf1 的请求/响应形状实现；表外的方法返回 `E_OP`。

| 方法 | 参数 | 成功结果 |
| --- | --- | --- |
| `hello` | 无 | `proto`、`fileshare`、`node:{id,name}` |
| `shares` | 无 | `shares:[{id,name,access,error}]` |
| `list` / `list_dir` | `share`、`path` | `entries:[{name,dir,size,mtime_ns}]` |
| `stat` | `share`、`path` | `entry:{name,dir,size,mtime_ns}` |
| `read` | `share`、`path`、`offset`、`len` | `payload:{body,size,eof}` + `data` |
| `write` | `share`、`path`、`offset`、`total`、`data` | `offset`、`done` |
| `mkdir` | `share`、`path` | 空对象 |
| `move` | `share`、`path`、`to` | 空对象 |
| `delete` | `share`、`path` | 空对象 |
| `hash` / `sha256` | `share`、`path` | `sha256`、`size` |
| `manifest` | `share`、`path`、可选 `limit` | `entries:[{path,dir,size,mtime_ns}]`、`truncated` |
| `manifest_sig` | `share`、`path` | `sig`、`count` |
| `manifest_page` | `share`、`path`、可选 `cursor`/`limit`/`sig` | `entries:[{path,dir,size,mtime_ns}]`、`sig`、`next`；sig 过期时 `reset:true` |
| `part` | `share`、`path` | `offset`（暂存文件大小） |

只广告一个共享：id `a10001`、名称「本机文件」、`access: write`、`error: null`。`share` 不等于该 id 时按 `E_TRAVERSAL` 拒绝。

- 列表最多 5000 条，目录在前、按小写名排序，跳过符号链接。
- `read` 的 `len` 缺省与上限都是 1 MiB（`MAX_CHUNK`），`offset` 夹到文件末尾，返回实际读到的字节。
- `write` 的 `data` 解码后不超过 1 MiB，否则 `E_LIMIT`；`total > 0` 时校验 `offset + size <= total`。数据先写 `<目标>.mozu-part`，`offset == 0` 时截断重来；`total > 0` 且 `offset + size >= total`，或 `offset == 0 && total == 0 && data` 为空时，用 `REPLACE_EXISTING` 原子替换目标。`total == 0` 但带非空 `data` 时只写暂存、不提交。目标目录不存在报 `E_NOTFOUND`。
- `mkdir` 幂等；同名文件的存在报 `E_IO`。
- `move` 覆盖已存在的目标，目标目录必须存在。
- `delete` 只删单层，目录非空时报 `E_IO`。
- `write`/`move`/`delete` 改动已存在的文件前，先把旧版本归档到应用私有目录 `filesDir/share-archive/<yyyy-MM-dd>/<共享根相对路径>`；归档尽力而为，失败只记日志、主操作照常返回 `ok`，细节见 `docs/android/ARCHIVE.md`。归档时刻写进 `<归档文件>.mozu-at` 边车（epoch 秒）；`delete` 的边车时间与删除记忆的 `at` 用同一个值。
- `hash` 流式读取 SHA-256，不在内存里整文件加载。
- `manifest` 递归收集文件，跳过 `.sync` 目录、符号链接与 `.mozu-part`，路径用 `/` 分隔；默认上限 20000 条；结果按实际编码字节截到 384 KiB 以内，被截断时置 `truncated: true`。
- `manifest_sig` 与 `manifest_page` 共用同一份清单：含目录（目录 `size=0`、`mtime_ns=0`），按 `path` 排序；`sig` 是逐条 `path + NUL + size + NUL + mtime_ns + LF` 的 SHA-256，与桌面端一致；清单缓存 30 秒，本地写操作后立即失效。`manifest_sig` 另返回 `root`（接收根指纹）与 `root_mode`（`carry`/`fresh`，无切根历史时省略）。
- `manifest_page` 的 `limit` 缺省 2000、范围 1–20000；每页按编码后 384 KiB 预算切分，`next` 指向下一页游标，末页为 0；传入的 `sig` 与当前不一致时返回 `{ok:true, reset:true, sig}`，桌面据此从头重拉。

### 接收目录

`ShareBackend` 把本地 op 与存储介质解耦，两个实现：

| 实现 | 根 | 元数据 |
| --- | --- | --- |
| `FileShareBackend` | `filesDir/bridge` | `File` |
| `SafShareBackend` | 用户选中的树 | `DocumentFile` / `DocumentsContract` |

- 设置页「接收目录」显示当前目录名，提供「选择目录」（`ActivityResultContracts.OpenDocumentTree`）与「恢复默认」。
- 选择目录分两阶段：`OpenDocumentTree` 返回后只校验 `DocumentFile.canRead/canWrite` 并暂存，当前根保持不变；界面弹「已选择新目录」，用户选「同步过去」（carry）或「只使用新目录」（fresh）才落盘，取消会释放这次拿到的持久化权限并保留旧根；只拉取任务在对话框里注明「本地文件保留，不会被上传」。未 commit 就离开设置页时，`onCleared` 释放已拿到的持久化权限。
- `ShareRootStore.commit(uri, mode)` 落盘树 URI、显示名、根指纹 `root_id` 与 `root_mode`；根指纹内部存储固定 `internal`，SAF 取 treeUri 的 SHA-256 前 16 位小写十六进制。`manifest_sig` 把 `root`/`root_mode` 带回桌面。
- 桌面任务把上一轮 `root` 记在任务行的 `remote_root`；只有两轮 root 都非空且不同才改写本轮的「删本地」：carry 且任务可写时改为重推；fresh、`root_mode` 缺失/未知或只拉取任务改记为 `stale`（任务行持久化），后续轮次跳过这些路径，远端出现同名文件时解冻；再次切根选 carry 时清空 `stale`。首轮建立基线、root 未变、对端不返回 root 时计划与旧版一致。
- 落盘成功后通道重启失败时，目录已经切换，提示「已切换，但通道重启失败；下次启动生效」，不把已落盘的切换报成选择失败。
- 改选与恢复默认都会释放上一棵树的持久化授权。
- 桥启动前校验 `persistedUriPermissions` 与 `DocumentFile.canRead/canWrite`：只有持久化授权确实不在时才清掉选择、提示「目录权限已失效，已回落默认接收目录」；授权还在但 provider 暂时查不到（SD 卡未挂载、provider 刚重启）只回落本次使用并保留选择，提示「所选目录暂时不可用」，等下次启动重试。
- 切根用 `DeviceBridge.restart()` 停掉旧通道再起新通道：切换是低频动作，op 路径上不必每帧读 DataStore，清单缓存也随新根自然重建；未配对时 `restart()` 是空操作。代价是切换瞬间在途 op 失败，桌面重试即可。
- 读写走 `ContentResolver.openFileDescriptor` + `ParcelFileDescriptor.AutoCloseInputStream/AutoCloseOutputStream`，按 1 MiB 分块，不整文件读入内存；数据流单一所有者，关闭流即关闭描述符（`truncate` 例外，立即 `close()`）。
- 覆盖写（`write` 提交与 `move` 覆盖目标）按「临时件 → 旧目标改名 `<目标>.mozu-bak` → 临时件改名目标 → 删 `.mozu-bak`」替换；改名阶段失败把 `.mozu-bak` 改回目标名、删除临时件并抛出原异常，不在目标上就地截断。删备份失败时新内容已就位，只记 `Log.w` 并留下 `.mozu-bak`。`.mozu-part`、`.mozu-bak`、`.mozu-move-<随机>` 都不出现在目录列表与清单里。SAF 的 rename 与删除不是同一事务，极端断电可能留下 `.mozu-bak` 或 `.mozu-move-<随机>` 残留。

### 路径校验

`SharePaths.resolve` 在拼接前拒绝：

| 输入 | 结果 |
| --- | --- |
| 含 NUL | `E_TRAVERSAL` |
| 含 `\` | `E_TRAVERSAL` |
| 以 `/` 开头 | `E_TRAVERSAL` |
| 盘符前缀（`X:`） | `E_TRAVERSAL` |
| 含 `.` 或 `..` 段（含 `a/../b`） | `E_TRAVERSAL` |
| 规范路径落在共享根之外 | `E_TRAVERSAL` |
| 经目录联接或符号链接落到根外 | `E_TRAVERSAL` |

空路径表示共享根。校验先用 `canonicalFile` 复核，再用 `toRealPath` 解析符号链接与 Windows 目录联接（junction）：`canonicalFile` 不解析联接，只靠它会把根内联接到根外的读写放过去。越界直接报错，不静默裁剪成根内路径；清单遍历也跳过真实位置在根外的条目。

SAF 侧沿用同一张表的字符串规则（`SafPaths.segments`），并把空段也按 `E_TRAVERSAL` 拒绝——SAF 没有 `canonicalFile` 兜底。逐段 `listFiles()` 按显示名匹配后，再校验文档 URI 与树 URI 的 authority 与 treeId 相同（`SafPaths.isUnderTree`），不信任 provider 返回的名字。

## 失败语义

op 执行失败不影响长轮询循环：执行器返回 `{ok:false, code, error}`，通道把它作为 `ok:false` 的结果帧发回，桌面按 mozf1 错误码处理。

| 代码 | 场景 |
| --- | --- |
| `E_TRAVERSAL` | 恶意路径、越界路径、`share` 不匹配 |
| `E_SHAPE` | 参数类型不对、`data` 不是合法 base64 |
| `E_NOTFOUND` | 路径或目标目录不存在 |
| `E_LIMIT` | 读写长度、清单条数超限 |
| `E_BUSY` | `write` 提交改名、`move`、`delete` 遇到目标被占用（`ErrnoException` 的 `EACCES`/`EBUSY`/`ETXTBSY`、本地 `AccessDeniedException`、`Device or resource busy`/`Text file busy`、SAF `SecurityException`）；暂存 `.mozu-part` 保留，桌面按 15 s→5 min 退避重试 |
| `E_IO` | 权限、磁盘、`ENOSPC`/`EIO`、删除非空目录等 IO 失败；`mkdir` 的 `SecurityException` 也在这里 |
| `E_OP` | 不在白名单内的 op |

通道级失败：401 或 403 `E_DEVICE` 需要重新配对（本地令牌由 `DeviceBridge` 自动删除），其它 403 只重试、不删令牌；429 只退避；`E_RECONNECT`/`E_NOOP` 属于协议内重试。分片被 400/413 拒绝后不能重发同一片——该 op 的结果已无法按 offset 装配，客户端丢弃剩余分片，桌面侧按超时处理。

## 生产分派

`monitor_server.py:6505-6531` 的 `/api/device/channel` 把请求交给 `device_channel.get_hub().handle_post()`，由 hub 维护每台设备的长轮询、待发 op 与结果帧。

桌面侧的文件操作经 `monitor_server.py:3762-3763` 的 `_fileshare_client` 进入 `fileshare_sync_peers.client_for_peer`：`peer.kind == "device"` 时返回 `DeviceFileshareClient`，它用 `hub.submit()`（`device_channel.py:526`）把 op 排进设备通道并等待结果，通道级故障映射成 `E_CONN`。

手机端在长轮询里取 op、执行、回报结果。当前接线的是文件共享 op（读、写、清单、删除等）与删除记忆 `tombstones`（`{path, at, size}` 分页，按路径小写排序，`next=0` 结束），白名单之外的 op 返回 `E_OP`。手机端没有删除记忆时返回空页而不是 `E_OP`，否则桌面会把该设备缓存成「不支持删除记忆」。

删除记忆存放在应用私有目录 `filesDir/bridge-state/`（`tombstones.json` + `snapshot.json`），与共享根解耦：`delete` 删文件前记一条，清单重算时把快照里消失的文件补记为墓碑；快照按清单请求的目录分开记录，墓碑路径恒为共享根相对（子目录清单消失的条目带目录前缀）；桌面 `_plan` 用 `_join(remote_path, rel)` 拼键查询，子目录任务同样命中；切根清空，保留 30 天、上限 20 万条。

## 已知缺口

- 切根会重启通道，切换瞬间在途 op 失败；桌面按超时或重试处理。
- 删除记忆的误判保护是「消失条数 > max(20, 上轮总数 / 2) 就判定后端不可读，本轮既不写墓碑也不更新快照」。SAF 根整体不可读时 `walk` 返回空，文件数不超过 20 的共享仍会被当成整树删除；宁可漏记也不反过来让桌面删本地文件。
- 快照首次建立的那一轮只写快照，不产生墓碑；装包后第一次同步前删掉的文件不会被追认为删除。
- 目录删除不单独记墓碑，目录里的文件在下一轮清单重算时按消失处理。
- SAF 的 `mtime` 由 provider 上报，部分 provider 精度较低或恒为 0，清单会出现 mtime 抖动；同步侧仍按 size + mtime 判定候选。
- `move` 优先用 `DocumentsContract.moveDocument`（目标已存在且源是文件时不调用，直接走三步替换），provider 不支持时退化为流式复制后删除，大文件移动会多一次全量 IO。
- SAF 侧覆盖写分三步（旧目标改名 `.mozu-bak`、临时件改名目标、删备份），rename 与删除不是同一事务；进程在改名阶段终止会留下 `.mozu-bak`，改名失败也可能留下 `.mozu-move-<随机>` 残留，清单与列表都会过滤这些名字，但残留文件需要手动清理。
- 选择目录后不校验可用空间；空间不足在写入时以 `E_IO` 暴露。
- 旧版本归档只在手机私有目录保留 30 天，没有恢复入口；过期即删。
