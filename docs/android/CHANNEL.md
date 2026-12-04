# Android 设备通道（反向 HTTP）

桌面端把文件共享请求投给手机，手机长轮询领取、执行、回报。连接方向始终是
「手机 → 桌面」的 HTTPS 请求，手机不监听端口。本分支只提供通道与桌面侧
客户端：`monitor_server.py` 的 `client_factory` 现在仍返回
`fileshare_protocol.FileshareClient`，把它接到 `DeviceFileshareClient` 由
pr-106 的同步任务 API 完成。

端点 `POST /api/device/channel`，只挂在网络入口（`lan` / `tailnet`），
回环入口不提供。TLS 与配对时是同一张自签证书：手机钉住指纹，指纹变化时
重新配对，不要带着旧指纹重试。

## 鉴权

- `Authorization: Bearer mozd_…`；设备令牌在配对时与设备 id 绑定。
- 请求体里出现 `device_id` 时必须与令牌绑定的一致，否则 `403 E_DEVICE`。
- 令牌只放请求头。结果分片、审计与日志里都不出现令牌。

## 请求形态

单次请求体上限 2 MiB（其他端点是 64 KiB）。超限分两层：

- 端点层：网关在读 body 之前就返回 `413`，响应体是 `{"error": "请求体过大"}`，
  没有 `code` 字段。
- hub 层：请求体在限额内，但分片、`payload`、`total` 或累计结果超限时返回
  `413 E_LIMIT`。

| 形态 | 请求体 | 响应 |
| --- | --- | --- |
| 领取 | `{"channel": "a1", "wait": 25}` | `{"op": {…}}` 或 `{}` |
| 回报 | `{"result": {…}}` | `{"ok": true}` |
| 关闭 | `{"close": true, "channel": "a1"}` | `{"ok": true}` |

- 服务端最多 hold 25 秒；`wait` 缺省 25，超过 25 按 25 处理，可以为 0。
- `channel` 由手机生成，`[A-Za-z0-9._:-]`、不超过 64 字符，用来区分
  「同一条连接」与「重连」；省略时按隐式通道处理。
- 空请求体 `{}` 等价于一次 `wait=25` 的领取。

`200 {}` 表示这段时间没有 op，立刻再领取即可。长轮询本身不消耗失败计数。

## 下发 op

```json
{"op": {"id": "7c1e0a3b9d24", "method": "read",
        "params": {"share": "docs", "path": "报告/预算.md", "offset": 0, "len": 1048576},
        "ts": 1795760000.0}}
```

`method` 是 mozf1 op 名：

| 类别 | op | `params` |
| --- | --- | --- |
| 握手 | `hello` | 无 |
| 共享 | `shares` | 无 |
| 目录 | `list` | `share`、`path` |
| 元数据 | `stat` | `share`、`path` |
| 清单 | `manifest`、`manifest_sig` | `share`、`path` |
| 清单分页 | `manifest_page` | `share`、`path`、`cursor`、`limit`、可选 `sig` |
| 读 | `read` | `share`、`path`、`offset`、`len` |
| 写 | `write` | `share`、`path`、`offset`、`total`，文件块是 `data`（base64） |
| 断点续传 | `part` | `share`、`path` |
| 目录操作 | `mkdir`、`delete` | `share`、`path` |
| 移动 | `move` | `share`、`path`、`to` |
| 哈希 | `hash` | `share`、`path` |

`params` 原样进入 mozf1 请求头。`write` 的文件块由桌面下发 op 时放在请求
参数 `params["data"]`（base64），手机解码后作为 mozf1 的二进制请求体；回报里的
`result.data` 只承载 `read` 的响应体（下载方向），`write` 的成功结果没有响应体
（`data` 为空、`total: 0`）。单个 op 的 `params`（含 `data`）JSON 编码后不超过
2 MiB，`write` 的文件块解码后不超过 1 MiB（mozf1 `MAX_CHUNK`），桌面按这个
粒度切分。

## 结果分片

```json
{"result": {"op_id": "7c1e0a3b9d24", "ok": true,
            "payload": {"ok": true, "size": 3145728, "eof": false},
            "data": "…base64…", "offset": 0, "total": 1048576, "final": false}}
```

- `op_id` 必须来自领取到的那条 op；`offset` 是已回报字节数，必须连续。
- 单分片解码后不超过 512 KiB；`payload` 是 mozf1 响应头，JSON 编码后不超过
  512 KiB，任意一片携带一次即可（后到的覆盖先到的）。超出单帧或累计上限时不抛异常，
  发一帧 `ok: false` + `E_LIMIT`（`结果超出单帧上限` / `结果超过 32 MiB`）即可。
- `total` 是本次结果的总字节数，同一条 op 的各分片必须一致；`final: true`
  表示最后一片。两者至少要给一个：给了 `total` 且累计等于它即视为完成。
- 一条结果累计不超过 32 MiB。`read` 的 1 MiB 数据块正好两个分片。
- 失败结果：`ok: false` + `error: {"code": "E_NOTFOUND", "message": "没有这个文件"}`，
  不能带 `data`，到达即完成。`code` 用 mozf1 错误码：`E_AUTH`、`E_NOSHARE`、
  `E_NOTFOUND`、`E_TRAVERSAL`、`E_READONLY`、`E_IO`、`E_LIMIT`。
- 分片可以按 `op_id` 乱序回报；同一条 op 内部必须按 offset 顺序。
- `payload` 会被桌面原样当作 mozf1 响应头，不要往里加通道字段。

回报响应：

| 状态 | 场景 |
| --- | --- |
| `200 {"ok": true}` | 分片已接受 |
| `400 E_SHAPE` | 形状不对（缺 `op_id`、`offset` 不连续、`ok` 不一致等） |
| `413 E_LIMIT` | 分片、`payload`、`total` 或累计结果超限 |
| `409 E_NOOP` | op 不存在、已过期或尚未下发 |
| `409 E_RECONNECT` | 通道已因重连失效 |
| `403 E_DEVICE` | `device_id` 与令牌不一致 |

## 通道与重连

- 换一个 `channel` 值即视为重连：旧通道上排队与在途的 op 全部以
  `409 E_RECONNECT` 失败，桌面侧把任务置为「等待」并在下一轮重试。
- `{"close": true}` 主动关闭。没有打开的通道时返回 `404 E_NO_CHANNEL`，
  `channel` 与当前不一致时返回 `409 E_CHANNEL_MISMATCH` 且不动已开的通道；
  这两种情况都表示没关掉，按重连流程换新 `channel`。关闭后下一条领取请求
  重新建立通道。
- 手机进程重启后换新的 `channel` 即可，不需要通知桌面。
- 并发：桌面可能同时下发多条 op（上限 8 条）。手机可以串行执行，按 `op_id`
  分开回报；也可以并行执行，但同一条 op 的分片不能交错。
- 超时：桌面等 60 秒后放弃这次同步调用；op 在 90 秒时被清理，对应的通道
  记录也一并丢弃。已完成的 op 记录保留 120 秒，期间重复回报返回
  `409 E_NOOP`。
- 同一设备 300 秒内累计 5 次 `400` / `409` 会被临时限流，返回
  `429 E_LIMIT` 并带 `Retry-After`（秒）；一次 `200` 重置计数。手机侧按
  `Retry-After` 退避，上限 600 秒。

## 手机侧循环

```text
channel = 生成一次（重连时换新值）
while true:
    r = POST /api/device/channel {"channel": channel, "wait": 25}
    op = r["op"] or continue
    reply = 执行 mozf1(op.method, op.params)   # write：先 base64 解码 params.data 作为请求体
    切片回报：offset 从 0 开始，每片 ≤ 512 KiB，
             首片带 payload，最后一片 final=true（或给 total）
```

执行失败时不要重试同一条 op 的不同分片：要么发一片 `ok: false` + `error`
宣告失败，要么让 op 超时。分片被 `400` / `413` 拒绝后不要重发同一片——这条
op 的结果已经无法按 offset 装配，丢弃它继续领下一条，桌面侧最终按超时处理。
只有 `401` 与 `403 E_DEVICE` 表示令牌失效；其它 `403` 只记错误、短暂退避后
继续，不删令牌。已知限制：网络入口未开启、Host 白名单或来源地址不对时服务端回
普通 `403`（无 `E_DEVICE`），客户端固定每 1 秒重试，配置修好前会持续重试，界面上
只显示「重试中」。

## 桌面侧契约

`mozunitor/fileshare/device_channel.py` 的 `DeviceFileshareClient` 与
`FileshareClient` 同方法集：`hello`、`shares`、`list_dir`、`manifest`、
`manifest_sig`、`manifest_page`、`part`、`stat`、`read`、`write`、`mkdir`、
`move`、`delete`、`sha256`、`close`。构造是
`DeviceFileshareClient(peer, hub=None, timeout=60.0)`：第二个参数是设备通道
hub，`timeout` 是单次 op 的等待上限（默认 60 秒）。通道级故障（超时、重连、
排队满）映射成 `FileshareError("E_CONN")`，同步任务因此进入等待而不是失败；
mozf1 的错误码原样透传。

审计事件：`device_channel_open`、`device_channel_close`（`reason` 为
`reconnect` 或 `device`）、`device_channel_op_timeout`、
`device_channel_result_reject`。事件只记设备 id、通道号、op id 与 IP，
不含令牌与文件内容。

## 已知缺口

- 审计事件写在 `<安装目录>/logs/security.jsonl`。`AuditLog` 的路径不随
  `MOZU_STATE_DIR` 走，隔离实例与自测没法把它改到临时目录（既有行为，与
  `security_http_selftest.py` 相同）。生产部署里 `<安装目录>` 就是该写的
  位置。
