# 桌面同步接设备通道

桌面 `SyncEngine` 通过 `DeviceFileshareClient` 把手机当作远端文件共享使用：同一个同步任务模型同时覆盖 mesh 节点与手机，区别只在客户端工厂。传输语义、base 快照与冲突规则沿用 `docs/SPEC-FILESHARE.md` §7；本文只写设备通道接进来之后的装配与行为。

## 装配

```python
from mozunitor.fileshare.device_channel import get_hub
from mozunitor.fileshare.sync import SyncEngine, SyncStore, device_client_factory

engine = SyncEngine(
    state_dir=STATE_DIR,
    store=SyncStore(FILESHARE_DIR / "sync.json"),
    client_factory=device_client_factory(get_hub(), timeout=60.0),
    peers=lambda: [{"id": "dev-…", "name": "手机", "online": True,
                    "fileshare": True}],
)
```

- 工厂对每个 peer 新建一个 `DeviceFileshareClient(peer, hub=hub, timeout=…)`；`peer["id"]` 是配对时生成的设备 id。`timeout` 默认 600 s，与 `FileshareClient` 一致，示例显式传 60 s 便于快速失败；生产分发显式传 600 s，与引擎默认一致，60 s 只在 selftest 里用。
- `peers` 是同步引擎唯一的设备来源，每行至少要有 `id`、`online`。设备不在列表或 `online=False` 时任务进入等待，不发通道请求。
- 手机侧发起的共享在 `shares()` 里出现，任务的 `share_id` 直接取共享 id，`remote_path` 为空表示共享根。
- 一个进程里多个任务共用同一个 hub；客户端本身很轻，任务结束即 `close`。

生产进程按 `peer["kind"]` 分发：`monitor_server.py` 的 `_fileshare_client` 对 `kind="device"` 返回 `DeviceFileshareClient`，其余仍走 mesh 隧道。`_fileshare_webdav_peers()` 在 mesh 行之后追加 `SECURITY.devices_snapshot()["devices"]` 中未吊销且 `scope="write"` 的设备（`scope` 缺失按 write 处理），`online` 由 `last_seen` 是否在 120 s 内决定；合并与分发逻辑在 `mozunitor/fileshare/sync_peers.py`，`SyncEngine` 不感知差异。生产装配由 `monitor_server.py:4143-4145` 把这两个函数传给引擎。

## 任务

`SyncStore.add` 建立任务后由引擎按 2 秒巡检调度，字段与本地/WebDAV 任务相同：

| 字段 | 设备通道下的取值 |
| --- | --- |
| `peer_id` | 设备 id |
| `share_id` | 手机共享 id |
| `local_path` | 桌面目录的绝对路径 |
| `remote_path` | 共享内子目录，空为根 |
| `mode` | `both` / `pull`；`pull` 不写手机 |
| `enabled` | 暂停开关，见下文 |

`state` 依次落在 `scanning`、`transferring`、`idle`；连接类失败进 `waiting`，文件级失败进 `retrying` / `error`。`stats` 记录 `files`、`bytes_out`、`bytes_in`、`conflicts`、`deletes`。

## 一轮同步

1. 扫描本地目录；从 base 快照与 `size`/`mtime_ns` 复用哈希，避免重复读内容。
2. 经通道拉远端清单：`manifest_sig` 判断是否变化，变化时按 `manifest_page` 分页取回，跳过 `.sync/` 与 `.mozu-part`。
3. 三方比较（base、本地、远端）生成动作：`push`、`pull`、`adopt`、`forget`、`refresh_remote`、`delete_local`、`delete_remote` 与两种冲突动作。
4. 逐条执行并更新 base；每完成一个动作保存一次断点记录，传输中每 1 MiB 更新一次进度。

传输粒度：

- 下载 `read` 每次 1 MiB，结果在通道侧按 512 KiB 分片回报（`result.data`）。
- 上传 `write` 每次 1 MiB，base64 放进 `params["data"]`，手机解码后作为 mozf1 请求体；`total` 是文件总大小，手机按 `offset == 0` 清理旧 part、收满后原子 rename。
- 大于 1 MiB 的文件具备断点能力：上传查远端 `part`，下载用本地 `.mozu-part`，记录在任务状态目录的 `xfer/<id>.json`。

## 断开与重连

通道级故障（op 超时、通道被新连接顶掉、排队满）在客户端映射为 `FileshareError("E_CONN")`，引擎把任务置为 `waiting` 并写 `waiting_reason`，按 5 / 30 / 120 / 600 秒退避重试；连续 5 次文件级失败才进 `error`。

手机重启后换一个新的 `channel` 值继续长轮询即可，不需要通知桌面：旧通道上的在途 op 以 `E_RECONNECT` 失败，正在跑的同步轮进入等待，下一轮自动用新通道。已传分片保留在 `.mozu-part`，重连后的第一轮从断点继续。

## 冲突

两侧同时改同一路径时保留两份，命名沿用 spec：

```text
<原名>.conflict-<设备名>-<YYYYMMDD-HHMMSS><扩展名>
```

- 远端版本更新时，本地旧文件改名为冲突副本，再拉取远端版本覆盖原路径。
- 本地版本更新时，远端旧文件改名为冲突副本，再推本地版本到原路径。
- 冲突副本纳入 base 并参与后续同步，因此两侧最终都持有原文件与副本；下一轮不会再为同一路径生成新副本。
- 设备名取任务的 `peer_name`，取不到时退回设备 id；同一秒内多次冲突会追加序号。

## 暂停与继续

暂停按「节点对」生效，不只停本机任务：暂停任一任务时，把该任务的对端写进本节点
`.state/fileshare/sync_pause.json`（`{"version":1,"peers":{<peer_id>:{"paused":true,"at":...}}}`），
同一对端上互为镜像的任务随后也进 `waiting`。对端每轮开始、传输中每 5 s 用 `sync_pause` 查询，
命中后写原因「对端已暂停同步」，15 s 后重试；恢复时删除注册项，两侧自动续传。旧版本或设备通道
回 `E_OP` 时按未暂停处理。

运行中的一轮在每个分块循环迭代前检查开关并中止，推方向每次迭代写 1 MiB：不写入新分块，保留
`.mozu-part`，任务落盘为 `paused`，本轮已传字节记入 `stats`，进度停止；继续时把 `enabled` 改回
`True`，随后 `_tick` 从断点续传，只补剩余字节。`paused` 状态的任务不受上一轮间隔门控限制，
继续后立即开跑。

- 中止点落在分块之间，已写入的分块对 `part` 可见；已传字节计入任务 `stats`，继续后累计值不回退。
- 冲突动作中途暂停时，该动作此前已完成的传输可能少计字节，只少计不多计。
- 本轮不保存 base，避免把未完成的动作记成已收敛。
- 暂停发生在扫描阶段时不产生断点，下一轮重新扫描。
- 任务未运行时暂停只影响调度，不改写 `last_run`。
- 双向同步的两侧任务共享同一个暂停注册表键；一侧恢复不会提前放行另一侧仍暂停的任务。

## 验证

```powershell
python tools\device_sync_selftest.py
python tools\device_channel_selftest.py
python tools\security_selftest.py
python tools\security_http_selftest.py
```

`tools/device_sync_selftest.py` 在临时目录与 `127.0.0.1` 随机端口上起一个假手机（直接调 mozf1 分发器，不经 HTTP 鉴权），用真实 `SyncEngine` + `DeviceFileshareClient` 跑完整链路：

| 场景 | 断言 |
| --- | --- |
| 20 MiB 目录树双向首轮 | 两侧哈希清单一致，120 秒内完成 |
| 双向新增与修改 | 两个方向各自收敛 |
| 同路径双改 | 生成冲突副本、两侧最终一致、重复轮不增生 |
| 假手机停止 | 任务 `waiting`，原因含「连接失败」 |
| 新通道重启 | 补齐离线期间新增并回到 `idle` |
| 传输中暂停 | 5 秒内停止、保留断点、继续后续传 |
| 通道往返 | 20 次 `hello` 中位数 < 200 ms |
| 20 MiB 上传 | ≥ 1 MiB/s，折算 100 MiB < 10 分钟 |

本机 loopback 假手机上的实测值（2026-11-27，Python 3.13）：

| 指标 | 实测 |
| --- | --- |
| 20 MiB 双向首轮 | 2.8 s |
| 通道 RTT 中位数 | 3.0 ms（20 次，最大 20 ms） |
| 20 MiB 上传 | 1.2 s，16.1 MiB/s |
| 100 MiB 折算 | 6 s |
| 传输中暂停 | 0.05 s 停止，断点 5.0 MiB，继续后补传 43.0 MiB（2.5 s） |

这些数字用于判断回归，不代表 Wi-Fi / 蜂窝网络的真实吞吐；真实链路的首轮耗时以手机侧日志为准。

假手机不校验设备令牌，通道鉴权、分片限流与审计由 `tools/device_channel_selftest.py` 覆盖；同步测试只用临时目录，不读写生产 `.state` 与 `logs`。
