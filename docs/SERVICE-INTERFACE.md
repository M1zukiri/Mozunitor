# 服务接入契约（`services[].interface` v1）

面向 Agent 与维护者。新增或修改服务接入时，只动两处：

1. `services.json` 里该服务的 `interface` 块；
2. 该服务自己的配置（如 Ollama 的模型参数、脚本参数）。

**不加中间层**：不写 sidecar、不加反向代理、不改被监控服务的代码、不改面板 Python。
服务保持原有监听（通常只绑 `127.0.0.1`）；跨机访问由 `mesh.expose` 声明，面板按声明建隧道与本机端口。

## 1. Agent 工作流

1. 读 `services.json` 中目标服务的现块与 `interface`（`grep -n '"id"' services.json` 定位）。
2. 读服务自己的接口或配置，确认探针地址、启动方式、可写参数名（Ollama：`/api/tags`、`/api/ps`、
   `/api/generate`；脚本服务：计划任务名与 `tools/ops/<服务>/` 下的脚本名）。
3. 只改 `services.json`；不把口令、token、密钥写进配置（见第 8 节）。
4. 校验：
   `python tools/validate_services.py --config services.json`，必须 exit 0。
5. 重启面板（或配置热加载）后看 `/api/state` 的 `items[].interface`：
   `{"declared": true, "valid": true, "errors": []}` 才算接入完成。
6. 校验失败时按错误里的 JSON 路径直接定位字段（见第 6 节），改完重跑第 4 步。

兼容：无 `interface` 的旧服务按 `probe/restart/stop/ops/settings` 继续可用，校验通过但面板标
「未声明接口」；**新增服务与修改配置必须带 `interface`**。

## 2. 顶层结构

```jsonc
"interface": {
  "version": 1,                       // 必须正好是 1
  "lifecycle": {                      // 四类必须齐全，缺一即 interface_invalid
    "status":  { ... },
    "start":   { ... },
    "restart": { ... },
    "stop":    { ... }
  },
  "mesh":     { "expose": false },    // 可选
  "advanced": {                       // 可选
    "panels":   [],
    "settings": [],
    "actions":  []
  }
}
```

## 3. lifecycle 四类

每一类**二选一**：不能执行时写 `{"unsupported": "非空原因"}`；能执行时写 `kind` + 该类必需字段。
不要用旧字段里的 `{"kind": "none"}`，新契约用 `unsupported`。

### 3.1 `status`：探针

| `probe.kind` | 必需字段 | 可选字段 |
| --- | --- | --- |
| `tcp` | `host`、`port`（1–65535） | — |
| `http` | `url`（`http://`/`https://`） | `ok`（状态码整数数组，默认 `[200]`）、`headers` |
| `process` | `name` 或 `names[]`（任一在跑即算在跑） | `cmd`（命令行子串）、`where`（`local`/`remote`） |
| `task` | `name`（计划任务名） | `where` |
| `remote-port` | `port` | — |

### 3.2 `start` / `restart`：拉起方式

| `kind` | 必需字段 |
| --- | --- |
| `ps1` | `path`（脚本绝对路径） |
| `vbs` | `path` |
| `exe` | `exe` |
| `service` | `name`（Windows 服务名） |
| `task` | `name`（计划任务名） |

可选透传字段（面板通用执行）：`args`、`cwd`、`env`、`hidden`、`log`、`kill_port`、
`kill_remote_port`、`wait_port`、`wait_remote_port`、`wait_process`、`wait_remote_process`、
`wait_s`、`warn`、`why`、`note`。

### 3.3 `stop`：终止方式

| `kind` | 必需字段 |
| --- | --- |
| `kill_port` | `port`（1–65535） |
| `kill_process` | `names[]`（非空进程名数组，先杀守护进程再杀主目标） |

## 4. `mesh.expose`：把本机服务借给已认证对端

`mesh` 缺省或 `expose: false` = 不暴露。`expose: true` 时三项全部必填：

| 字段 | 规则 |
| --- | --- |
| `target` | `host:port`；host 只允许回环地址：`127.0.0.1`（含 `127.0.0.0/8`）、`localhost`、`::1` |
| `port` | 1024–65535（对端在本机 `127.0.0.1` 建的端口；占用时顺延，面板可覆盖） |
| `protocol` | 必须是 `"tcp"` |

对端建立隧道后只绑 `127.0.0.1`，不碰网络入口，不需要额外防火墙规则。

## 5. `advanced`：只读面板、可写参数、动作

三个数组里的 `id` 必须在各自数组内唯一。

### 5.1 `panels[]`：只读数据

| 字段 | 规则 |
| --- | --- |
| `id` | 非空、数组内唯一 |
| `title` | 展示标题（可选） |
| `kind` | `builtin`（需 `source`，复用面板现有视图）/ `http`（需 `url`，可选 `method`、`map`）/ `script`（需 `script`，`tools/ops/<服务>/` 下相对路径） |

### 5.2 `settings[]`：白名单可写参数

| 字段 | 规则 |
| --- | --- |
| `id` | 非空、数组内唯一；写接口只接受这里声明过的 id |
| `label` | 非空 |
| `type` | `int` / `float` / `bool` / `choice` / `string` / `text` |
| `choices` | `type=choice` 时必填，非空数组 |
| `min` / `max` / `step` | `int`/`float` 可选，`min ≤ max` |
| `adapter` | 必填，见 5.4 |

### 5.3 `actions[]`：动作按钮

| 字段 | 规则 |
| --- | --- |
| `id` | 非空、数组内唯一 |
| `title` | 非空 |
| `level` | `read` 或 `write`（`write` 才持重启锁，写操作仍走 CSRF + 审计 + 确认） |
| `fields[]` | 可选；每项 `name`、`type`（同 5.2），`choice` 需 `choices` 或 `from`（引用某个 panel 的 `map`） |
| `adapter` | 必填，见 5.4 |

### 5.4 adapter

对象形式 `{"kind": ..., ...}`；也接受 builtin 别名字符串。

| `kind` | 用途 | 必需字段 |
| --- | --- | --- |
| `json_file` | 读/写一个 JSON 文件的键 | `path`（可选 `keys`：字段名 → 文件键） |
| `http_json` | GET 读 / POST 写 HTTP JSON | 读：`get`/`url`；写：`set`/`url`；`url` 至少一个（可选 `method`） |
| `script` | 运行 `tools/ops/<服务>/` 下的白名单脚本 | `script`（相对路径，只允许 `.ps1`/`.py`/`.cmd`） |
| `st_settings` / `rag_config` / `ollama_load_defaults` / `ollama_env` / `file_json` | builtin 别名，行为由面板实现 | 无 |

脚本类参数只经环境变量下发：`MOZU_SCRIPT_PATH`、`MOZU_ROOT`、`MOZU_SERVICE_ID`、
`MOZU_SERVICE_NAME`、`MOZU_OP_ID`、`MOZU_NODE_ID`，表单字段为 `MOZU_FIELD_<NAME>`。

## 6. 错误定位

离线校验（与后端加载/写回同一份规则，只用标准库）：

```bat
python tools\validate_services.py
python tools\validate_services.py --config temp\services-test.json
```

全部通过 exit 0；有错误 exit 1，并逐条打印带 JSON 路径的错误，例如：

```text
[FAIL] expose-no-target（expose 缺 target）
  - services[2].interface.mesh.target: expose=true 时必须为 host:port（例如 127.0.0.1:11434，当前 None）
```

- 路径里的 `services[2]` 是 `services` 数组下标（0 起）；`interface` 之后逐级对应字段与数组下标。
- 后端把同一批错误挂在 `/api/state` 的 `items[].interface = {"declared","valid","errors"}`；
  `valid=false` 时面板禁用该服务动作并列出全部错误。
- 一次返回全部错误，不静默取第一条；改完必须重跑校验。

常见错误 → 修法：

| 错误路径 | 原因 | 修法 |
| --- | --- | --- |
| `...lifecycle.stop` | 四类缺一类 | 补 `{"unsupported": "原因"}` 或合法 stop |
| `...lifecycle.start.unsupported` | 原因空串/空白 | 写非空原因，或改成合法 `kind` |
| `...mesh.target` | `expose=true` 但 `target` 缺失/不是 host:port | 补 `"127.0.0.1:11434"` |
| `...mesh.target`（host 非回环） | 写了局域网地址/`0.0.0.0` | 改成服务真实监听的回环地址 |
| `...mesh.port` | 端口缺失或 <1024 | 换成 1024–65535 |
| `...mesh.protocol` | 不是 `tcp` | 写 `"tcp"` |
| `...advanced.settings[0].adapter` | 适配器未声明/未知 | 从 5.4 白名单里选 |
| `...advanced.panels[0].script` | 绝对路径或含 `..` 或扩展名不符 | 改成 `tools/ops/<服务>/` 下相对路径 |
| `...advanced.actions[1].id` | id 重复 | 改成唯一 id |

## 7. 示例

### 7.1 Ollama：模型面板 + keep_alive

```json
{
  "id": "ollama",
  "name": "Ollama",
  "interface": {
    "version": 1,
    "lifecycle": {
      "status": {"probe": {"kind": "http", "url": "http://127.0.0.1:11434/api/tags", "ok": [200]}},
      "start": {"kind": "exe", "exe": "C:/LLMdeploy/ollama/ollama.exe", "args": ["serve"],
                "cwd": "C:/LLMdeploy/ollama", "wait_port": 11434, "wait_s": 30},
      "restart": {"kind": "exe", "exe": "C:/LLMdeploy/ollama/ollama.exe", "args": ["serve"],
                  "kill_port": 11434, "wait_port": 11434, "wait_s": 30},
      "stop": {"kind": "kill_port", "port": 11434, "warn": "会卸载已加载模型"}
    },
    "mesh": {"expose": true, "target": "127.0.0.1:11434", "port": 11434, "protocol": "tcp"},
    "advanced": {
      "panels": [
        {"id": "loaded", "title": "已加载模型", "kind": "http",
         "url": "http://127.0.0.1:11434/api/ps", "method": "GET", "map": "models"}
      ],
      "settings": [
        {"id": "keep_alive", "label": "常驻时长", "type": "choice",
         "choices": ["5m", "30m", "-1"],
         "adapter": {"kind": "http_json",
                     "get": "http://127.0.0.1:11434/api/ps",
                     "set": "http://127.0.0.1:11434/api/generate"}}
      ],
      "actions": [
        {"id": "load", "title": "加载模型", "level": "write",
         "fields": [{"name": "model", "type": "choice", "from": "loaded"}],
         "adapter": {"kind": "http_json", "method": "POST",
                     "url": "http://127.0.0.1:11434/api/generate"}}
      ]
    }
  }
}
```

### 7.2 网页后端：HTTP 探针 + 进程拉起 + 本地配置写参数

```json
{
  "id": "demo-web",
  "name": "示例 Web 后端",
  "interface": {
    "version": 1,
    "lifecycle": {
      "status": {"probe": {"kind": "http", "url": "http://127.0.0.1:8080/health", "ok": [200]}},
      "start": {"kind": "ps1", "path": "C:/svc/web/start.ps1", "wait_port": 8080, "wait_s": 20},
      "restart": {"kind": "ps1", "path": "C:/svc/web/restart.ps1",
                  "kill_port": 8080, "wait_port": 8080, "wait_s": 20},
      "stop": {"kind": "kill_port", "port": 8080}
    },
    "advanced": {
      "panels": [
        {"id": "health", "title": "健康检查", "kind": "http", "url": "http://127.0.0.1:8080/health"}
      ],
      "settings": [
        {"id": "max_workers", "label": "工作线程", "type": "int", "min": 1, "max": 32,
         "adapter": {"kind": "json_file", "path": "C:/svc/web/config.json",
                     "keys": {"max_workers": "max_workers"}}}
      ],
      "actions": [
        {"id": "restart", "title": "重启", "level": "write",
         "adapter": {"kind": "script", "script": "restart.ps1"}}
      ]
    }
  }
}
```

### 7.3 WLAN 自动登录脚本：计划任务 + 口令只在操作时输入

```json
{
  "id": "wlan-autologin",
  "name": "WLAN 自动登录",
  "interface": {
    "version": 1,
    "lifecycle": {
      "status": {"probe": {"kind": "task", "name": "WLAN-AutoLogin"}},
      "start": {"kind": "task", "name": "WLAN-AutoLogin"},
      "restart": {"kind": "task", "name": "WLAN-AutoLogin"},
      "stop": {"kind": "kill_process", "names": ["wlan-autologin"]}
    },
    "advanced": {
      "actions": [
        {"id": "login", "title": "立即登录", "level": "write",
         "fields": [
           {"name": "username", "type": "string"},
           {"name": "password", "type": "text", "note": "一次性输入，由脚本消费，不落 services.json"}
         ],
         "adapter": {"kind": "script", "script": "login.ps1"}}
      ]
    }
  }
}
```

脚本放 `tools/ops/wlan-autologin/login.ps1`，口令经 `MOZU_FIELD_PASSWORD` 读取；脚本自己的凭据
存储（Windows 凭据管理器/DPAPI）不进 `services.json`。

### 7.4 暴露端口：把本机 8080 借给已认证对端

```json
{
  "id": "shared-web",
  "name": "共享 Web 服务",
  "interface": {
    "version": 1,
    "lifecycle": {
      "status": {"probe": {"kind": "tcp", "host": "127.0.0.1", "port": 8080}},
      "start": {"kind": "exe", "exe": "C:/svc/web/web.exe", "wait_port": 8080, "wait_s": 20},
      "restart": {"kind": "exe", "exe": "C:/svc/web/web.exe",
                  "kill_port": 8080, "wait_port": 8080, "wait_s": 20},
      "stop": {"kind": "kill_port", "port": 8080}
    },
    "mesh": {"expose": true, "target": "127.0.0.1:8080", "port": 18080, "protocol": "tcp"}
  }
}
```

对端控制会话认证通过后，本机会出现 `127.0.0.1:18080`；A 侧服务本身不需要任何改动。

## 8. 安全约束

- 口令、token、密钥、私网地址不写进 `services.json`（真实配置本身也不入库）。凭据只放服务自己的
  配置/凭据存储；需要人工输入的口令用 `type: "text"` 字段，由脚本经 `MOZU_FIELD_*` 消费。
- 脚本只能放 `tools/ops/<服务>/` 下，扩展名只允许 `.ps1`/`.py`/`.cmd`；绝对路径与 `..` 一律拒绝。
- `mesh.expose` 只接受回环 target；不要改成 `0.0.0.0`、局域网地址或公网地址。
- 写操作（settings/actions）由面板统一走 CSRF、审计与确认弹窗；配置里只声明 `level`。
- 只读面板的 `kind: http` 地址应指向本机回环或受信服务，不要把外部不可信 URL 作为数据源。

## 9. 相关文件

- `tools/validate_services.py`：离线校验器，与后端同一份规则；exit 0/1。
- `tools/schema/service-interface.schema.json`：draft 2020-12 JSON Schema，描述形状；
  权威语义规则在 `mozunitor/services/contract.py`。
- 后端加载：`services[].interface` 校验失败仍加载该服务，但标 `interface_invalid` 并禁用动作。
