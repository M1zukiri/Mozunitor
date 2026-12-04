# 文件共享：桌面 1.3.16 与 Android 客户端契约

桌面端 1.3.16 增加了节点对暂停、共享读句柄、占用退避与归档硬链接。本文给 Android 客户端一份可执行的对照表，说明哪些协议要接、文件操作在 Android 上怎么落、哪些行为可以明确不支持。语义权威仍是 `docs/SPEC-FILESHARE.md` §7，设备通道装配见 `docs/android/SYNC.md`。

## 1. 能力与兼容

| 桌面版本 | 新增能力 | Android 侧 |
| --- | --- | --- |
| 1.3.15 | `tombstones`（归档删除记忆）、任务 `ignore` | 已实现；没有记忆时回空页，不要回 `E_OP` |
| 1.3.16 | `sync_pause`（节点对暂停）、共享删除读句柄、占用退避、删除归档硬链接 | `sync_pause` 可先回 `E_OP`；文件操作按 §3 对齐 |

- 未知 op 一律回 `{"ok":false,"code":"E_OP","error":"未知操作"}`。桌面把 `E_OP` 当作「对端能力缺失」并降级，不算任务失败。
- 连接失败、超时回 `E_CONN`；参数非法回 `E_LIMIT` / `E_OP`；不要用 `E_IO` 表达「不支持」。
- 响应统一 `{ok:true,...}` 或 `{ok:false,code,error}`；分页接口保留 `next`，`next=0` 结束。

## 2. 协议增量

### 2.1 `sync_pause`

```text
请求：{}（无参数）
响应：{ok:true, paused:true|false}
```

- 语义是「请求方节点是否被目标节点暂停」。桌面每轮开始查一次，传输中每 5 s 查一次；`paused=true` 时任务进入 `waiting`，原因写「对端已暂停同步」，15 s 后重试。
- 手机作为被动设备端时回 `E_OP` 即可；桌面会缓存「不支持」并继续。手机若自己跑同步任务，按 §4 实现。

### 2.2 `tombstones`

已在 1.3.15 实现，参数 `share`、`since`、`cursor`、`limit`，响应 `{ok, entries:[{path,at,size}], next, total}`。路径相对共享根、`/` 分隔、按小写排序；`at` 是删除时刻的 epoch 秒。桌面只在「远端没有、本地有、base 无记录」时使用。

## 3. 文件操作

### 3.1 句柄生命周期

- 每次读/写只在一个分块内持有句柄，块结束立即关闭；不要把 `FileInputStream`、`ParcelFileDescriptor` 或 `FileChannel` 缓存到任务级。
- 上传一个 1 MiB 分块 = 打开、写、关闭；下载同理。暂停或网络等待开始时不得仍持有目标文件的句柄。
- SAF 下用 `ContentResolver.openFileDescriptor(uri, "r"/"w")` 按次打开；归档目录在应用私有目录时用 `java.io.File`。
- 重命名/删除后旧句柄仍指向旧 inode；后续操作按路径重新解析，不要复用旧 FD。

### 3.2 原子替换

- 临时文件放目标同目录，命名沿用 `.mozu-part`；收满后 `Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`。
- SAF 不支持 `ATOMIC_MOVE` 时用「复制到临时文件 → `DocumentsContract.renameDocument` → 删除旧文件」，失败回滚临时文件；不要就地截断目标。
- 覆盖前先归档（§3.4），再替换。

### 3.3 占用分类

| 现象 | 处理 |
| --- | --- |
| `EBUSY`、`ETXTBSY`、`EACCES`（仅发生在 rename/delete） | 按文件退避 15/30/60/120/300 s，保留 `.mozu-part`，不计入失败次数 |
| `IOException` 文案含 `Device or resource busy` | 同上 |
| SAF `SecurityException`（目标被其它应用占用） | 同上 |
| `ENOSPC`、`EIO`、父目录不存在 | 正常失败，累加 `attempts`，5 次后 `error` |
| 路径不存在 | 按删除/跳过处理，不算占用 |

退避到期后重试同一动作；连续 5 次仍占用才升级为任务错误。

### 3.4 归档与硬链接

- 删除、覆盖写、MOVE 覆盖目标前先归档；归档根 `.state/fileshare/archive/<share>/<YYYY-MM-DD>/<rel>`。
- 同卷且能拿到 `java.io.File` 时用 `Os.link(source, target)`（API 21+）或 `Files.createLink`；跨卷、SAF、`ErrnoException` 回退为复制。
- 硬链接归档不改原文件的 mtime；归档时间写边车 `<归档文件>.mozu-at`（epoch 秒文本）。复制归档同样写边车，并保留原 mtime。
- `tombstones` 的 `at` 取边车时间；清理按边车时间，删归档时一并删边车。
- 不要对硬链接目标调用 `setLastModified`，否则会改到原文件。

## 4. 暂停（节点对）

- 暂停粒度是「节点对」，不是单个任务：同一对端上互为镜像的两个任务（A→B、B→A）必须一起停。
- 暂停方在自己的 `.state/fileshare/sync_pause.json` 写：

```json
{"version":1,"peers":{"<peer_id>":{"paused":true,"at":1796000000.0}}}
```

- 目标节点的 `sync_pause` 只读这份注册表，按请求方 `peer_id` 查；同文件原子写（临时文件 + rename）。
- 恢复时先删该 peer 的条目，再允许任务运行；同一 peer 仍有暂停任务时保留条目。
- 手机只做设备端时不写注册表，也不主动发起拉取；桌面任务暂停后不会再发写请求。

## 5. 验收

```powershell
python tools\fileshare_sync_selftest.py
python tools\fileshare_handles_selftest.py
python tools\device_channel_selftest.py
python tools\device_sync_selftest.py
```

| 场景 | 断言 |
| --- | --- |
| 上传中目标被改名 | 分块继续成功，结束后按新路径收尾 |
| 目标被独占打开 | 该文件退避，任务不失败，其它文件继续 |
| 删除归档 | 同卷为硬链接、边车时间正确、`prune_archive` 按边车时间清理 |
| 暂停传播 | A 暂停后 B 的任务 15 s 内进 `waiting`，原因含「对端已暂停同步」 |
| 恢复 | B 的任务在下一轮自动续传，不重复已传分块 |

## 6. 桌面实现对应

| 行为 | 位置 |
| --- | --- |
| 共享读句柄 | `mozunitor/fileshare/sync.py` 的 `_open_shared_read` |
| 占用判定 | `mozunitor/fileshare/sync.py` 的 `_is_busy_error` |
| 归档硬链接与边车 | `mozunitor/fileshare/snapshot.py` 的 `archive_copy` / `_archive_at` |
| 暂停注册表与 op | `mozunitor/fileshare/protocol.py` 的 `_paused_peers` / `sync_pause` |
| 引擎侧传播 | `mozunitor/fileshare/sync.py` 的 `_remote_paused` / `_transfer_stop` |
