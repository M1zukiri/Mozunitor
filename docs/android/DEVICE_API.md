# 设备作用域同步 API

已配对手机读取「属于自己」的同步任务、暂停/继续/立即同步，以及读取这些任务
产生的冲突副本。三个端点只挂在网络入口（`lan` / `tailnet`），回环入口不提供。

数据范围只有一条判据：同步任务的 `peer_id` 等于设备令牌绑定的设备 id。别的
设备的任务在本 API 里不存在——读取时被过滤掉，按 id 操作时返回 `404`。

- 基础地址：`https://<桌面地址>:<网络入口端口>`，与配对、设备通道同一张自签证书。
- 响应体都是 JSON；请求体上限 64 KiB。
- 契约版本：1（2026-11-27）。

## 鉴权

```http
Authorization: Bearer mozd_…
```

- 与 `POST /api/device/channel` 复用同一套设备令牌；也接受
  `X-Mozunitor-Device-Token: mozd_…`（优先级见 `CHANNEL.md`）。
- 令牌在配对时与设备 id 绑定，只存 SHA-256。本 API 的响应、审计、日志都不出现令牌。
- 两个 `GET` 接受 `read` 或 `write` scope；`POST` 需要 `write` scope。
- 设备令牌走的是 Bearer 鉴权，不要求 `X-CSRF-Token`；`POST` 必须带
  `Content-Type: application/json`，否则 `415`。
- 面板会话、mesh 令牌、节点令牌即使通过了网关的 scope 检查，也没有设备身份，
  三个端点一律返回 `401 E_DEVICE`；面板会话发 `POST` 还须先通过 CSRF 校验。

## GET /api/device/sync

读取本设备的同步任务。

```http
GET /api/device/sync HTTP/1.1
Authorization: Bearer mozd_…
```

`200`：

```json
{
  "ok": true,
  "device": {"id": "dev_9f3a1c2b7e44", "name": "Pixel 9"},
  "tasks": [
    {
      "id": "a1b2c3",
      "name": "照片",
      "enabled": true,
      "state": "transferring",
      "mode": "both",
      "local_path": "C:\\Users\\me\\Pictures\\Phone",
      "remote_path": "DCIM/Phone",
      "stats": {"files": 128, "bytes_in": 73400320, "bytes_out": 1048576,
                "conflicts": 2, "deletes": 3},
      "progress": {"running": true, "phase": "pull", "done": 42, "total": 128,
                   "bytes": 12582912, "speed_bps": 3145728.0},
      "waiting_reason": "",
      "next_try": 0
    }
  ]
}
```

没有任务时 `tasks` 是 `[]`，其余字段不变。任务按创建顺序返回。
同步引擎未启动时返回 `400 {"ok": false, "error": "同步引擎未启动"}`，与 `POST` 一致。
本端点只读内存，不限制请求频率。

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `device.id` | string | 令牌绑定的设备 id |
| `device.name` | string | 配对时登记的设备名 |
| `tasks[].id` | string | 任务 id，6 位十六进制 |
| `tasks[].name` | string | 任务名，1–32 字符 |
| `tasks[].enabled` | bool | `false` = 已暂停（界面开关关闭） |
| `tasks[].state` | string | `idle` / `scanning` / `transferring` / `waiting` / `retrying` / `paused` / `error` |
| `tasks[].mode` | string | `both` = 双向同步，`pull` = 只从设备拉取 |
| `tasks[].local_path` | string | 桌面侧同步目录的绝对路径 |
| `tasks[].remote_path` | string | 设备共享根下的相对路径，`""` 表示共享根 |
| `tasks[].stats` | object | 累计计数：`files`、`bytes_in`（下载）、`bytes_out`（上传）、`conflicts`、`deletes` |
| `tasks[].progress` | object | 本轮进度：`running`、`phase`（`scan` / `push` / `pull` / `delete`）、`done`、`total`、`bytes`、`speed_bps`；空闲时 `running=false`、数值为 `0` |
| `tasks[].waiting_reason` | string | `waiting` / `retrying` 的中文原因，其他状态为 `""` |
| `tasks[].next_try` | number | 下次重试的 Unix 秒，`0` = 不等待重试 |

`state` 与 `enabled` 的组合：`enabled=false` 且本轮未运行时总是 `paused`；
恢复后服务端在下一次调度（≤ 2 秒）把 `state` 改回 `idle` 并重新开始一轮。

## POST /api/device/sync

暂停、继续或立即同步本设备的一个任务。

```http
POST /api/device/sync HTTP/1.1
Authorization: Bearer mozd_…
Content-Type: application/json

{"op": "pause", "id": "a1b2c3"}
```

| `op` | 动作 | 成功后的服务端状态 |
| --- | --- | --- |
| `pause` | `enabled=false` | 正在传输的任务在下一个分块边界（每块 ≤ 1 MiB）停下并置 `state=paused`，通常 ≤ 5 秒；正在扫描超大目录时会在本轮扫描结束后停下。`200` 返回时 `state` 可能仍是 `transferring`，以随后 `GET` 到 `paused` 为准 |
| `resume` | `enabled=true` | 下一次调度（≤ 2 秒）重新开始一轮，`state` 离开 `paused` |
| `run` | 触发一次同步 | 清掉重试等待并立即排队；`200` 只表示已受理，是否完成要轮询 `GET /api/device/sync` |

`run` 对已暂停（`enabled=false`）的任务不会绕开暂停：请求直接返回
`400 {"ok": false, "error": "任务已暂停，请先继续同步"}`，不产生任何传输；需要先 `resume`。

`pause` / `resume` 幂等：重复调用仍返回 `200`。

`200`：

```json
{"ok": true, "tasks": [{"id": "a1b2c3", "name": "照片", "enabled": false,
                        "state": "paused", "mode": "both",
                        "local_path": "C:\\Users\\me\\Pictures\\Phone",
                        "remote_path": "DCIM/Phone",
                        "stats": {"files": 128, "bytes_in": 73400320,
                                  "bytes_out": 1048576, "conflicts": 2,
                                  "deletes": 3},
                        "progress": {"running": false, "phase": "", "done": 0,
                                     "total": 0, "bytes": 0, "speed_bps": 0.0},
                        "waiting_reason": "", "next_try": 0}]}
```

`tasks` 的字段与 `GET /api/device/sync` 完全一致，且同样只含本设备的任务。上面是停下后的样子；`pause` 的 `200` 可能在分块结束前返回，此时 `state` 仍是 `transferring`。

错误：

| HTTP | 场景 | 响应体 |
| --- | --- | --- |
| `400` | `op` 不是 `pause` / `resume` / `run` | `{"ok": false, "error": "未知操作"}` |
| `400` | `run` 一个已暂停的任务 | `{"ok": false, "error": "任务已暂停，请先继续同步"}` |
| `400` | 同步引擎未启动 | `{"ok": false, "error": "同步引擎未启动"}` |
| `400` | 请求体不是合法 JSON 对象 | `{"error": "请求体不是合法 JSON"}` 或 `{"error": "请求体不是 JSON 对象"}` |
| `401` | 没有令牌或令牌无效 | `{"error": "需要登录", "auth_required": true, "level": "<路由 scope>"}`；GET 为 `read`，POST 为 `write` |
| `401` | 令牌有效但不是设备令牌 | `{"ok": false, "error": "该接口只接受设备令牌", "code": "E_DEVICE"}` |
| `403` | 只读设备调用 `POST` | `{"error": "权限不足", "auth_required": true, "level": "write"}` |
| `403` | 从回环入口访问 | `{"error": "该接口只允许网络入口访问", "auth_required": true, "level": ""}` |
| `404` | 任务不存在，或不属于本设备 | `{"ok": false, "error": "没有这个同步任务"}` |
| `409` | `run` 时该任务已经在一轮同步中 | `{"ok": false, "error": "已有操作在执行，请稍候再试"}` |
| `415` | `Content-Type` 不是 `application/json` | `{"error": "Content-Type 必须是 application/json", "auth_required": false, "level": "write"}` |
| `413` | 请求体超过 64 KiB | `{"error": "请求体过大"}` |

不存在与不属于本设备返回同一个 `404` 文案，不泄露任务是否存在。

## GET /api/device/conflicts

读取本设备任务目录里的冲突副本。

```http
GET /api/device/conflicts HTTP/1.1
Authorization: Bearer mozd_…
```

`200`：

```json
{
  "ok": true,
  "conflicts": [
    {
      "task_id": "a1b2c3",
      "path": "docs/预算.md",
      "local": "docs/预算.conflict-Pixel 9-20261127-193012.md",
      "remote": "DCIM/Phone/docs/预算.conflict-Pixel 9-20261127-193012.md",
      "kept": "both",
      "at": "2026-11-27T19:30:12+08:00"
    }
  ],
  "truncated": false
}
```

没有冲突时 `conflicts` 是 `[]`。`truncated=true` 表示冲突超过单次上限、只返回了前
1000 条；调用方应提示用户到桌面端查看完整列表。

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `task_id` | string | 冲突所属任务；附加字段，便于与任务列表关联 |
| `path` | string | 冲突涉及的原文件，相对任务 `local_path`，`/` 分隔 |
| `local` | string | 桌面侧冲突副本，相对任务 `local_path` |
| `remote` | string | 设备侧冲突副本，相对设备共享根（含任务的 `remote_path` 前缀） |
| `kept` | string | 固定 `"both"`：冲突处理时两端各保留一份副本，原路径被胜出版本覆盖；引擎不记录胜出侧 |
| `at` | string | 冲突副本生成时间，ISO 8601 带本地时区偏移；文件名无法解析时为 `""` |

口径：

- 只枚举 `local_path` 下的冲突副本；共享目录（`/api/fileshare/*` 的 share 根）
  里的冲突不在本端点返回。
- 归属按任务 `peer_id` 判定，不看文件名里的设备名（设备改名后旧任务仍归原设备）。
- 冲突文件名规则见 `SYNC.md`：`<原名>.conflict-<设备名>-<YYYYMMDD-HHMMSS><扩展名>`。
- 单次最多返回 1000 条，超出时 `truncated=true`。
- 本端点每次都要遍历该设备的任务目录，因此同一设备 2 秒内只放行一次；
  重复请求返回 `429`，`Retry-After` 是建议等待的整秒数。

错误：

| HTTP | 场景 | 响应体 |
| --- | --- | --- |
| `401` | 没有令牌或令牌无效 | 同 `GET /api/device/sync` 的网关 `401` |
| `401` | 令牌有效但不是设备令牌 | `{"ok": false, "error": "该接口只接受设备令牌", "code": "E_DEVICE"}` |
| `403` | 从回环入口访问 | 同网关 `403` |
| `429` | 同一设备 2 秒内重复请求 | `{"ok": false, "error": "请求过于频繁", "code": "E_LIMIT", "retry_after": 1.7}`，并带 `Retry-After` 头 |
| `500` | 遍历任务目录失败 | `{"ok": false, "error": "<系统错误>"}` |

## 审计

三个端点的路由都声明 `audit=True`，事件写入 `logs/security.jsonl`：

| 事件 | 触发 | 字段 |
| --- | --- | --- |
| `device_sync_pause` / `device_sync_resume` / `device_sync_run` | 每次成功的 `POST` | `device`、`task`、`ip` |
| `device_sync_denied` | `401` 非设备身份、`400` 未知 op、`404` 任务不存在或不属于本设备、`409` 正在同步 | `device`（无设备身份时 `"-"`）、`task`（未带任务 id 时 `"-"`）、`op`（未带 op 时 `"-"`）、`reason`（`unauth` / `bad_op` / `not_found` / `busy`）、`ip` |
| `device_sync_list` | `GET /api/device/sync`，同一设备 5 分钟内最多一条 | `device`、`tasks`（本次返回的任务数，int）、`ip` |
| `device_sync_conflicts` | `GET /api/device/conflicts`，同一设备 5 分钟内最多一条 | `device`、`conflicts`（本次返回的冲突数，int）、`ip` |

`GET` 做低频采样是为了避免 pr-108 的轮询把审计文件刷满；`POST` 每次都记。
上表列出的四条拒绝（`401` 非设备身份、`400` 未知 op、`404` 任务不存在或不属于本设备、`409` 正在跑）各写一条 `device_sync_denied`，不做节流，便于排查被吊销或越权的设备；`400` 任务已暂停、`400` 同步引擎未启动、`403` 网关拒绝不写。

## 已知限制

- `409` 的判定与真正入队不是原子操作：极端竞争下可能两个请求都拿到 `409`，或一个
  空闲任务在判定后被调度线程抢先开跑；客户端按 `409` 退避重试即可。
- 任务在 `POST` 处理期间被删除时，可能返回 `400`（引擎报「没有这个同步任务」）而
  不是 `404`。
- 两个任务指向同一个本地目录时，冲突副本会按两个任务各枚举一次，可能出现重复行。
- 冲突文件名里的设备名取自任务创建时的 `peer_name`；设备改名后旧任务产生的副本
  仍带旧名，归属仍以 `peer_id` 为准。
