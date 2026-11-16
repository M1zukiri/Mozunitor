# 示例：远端 Ollama 经 Mozunitor 给本机使用

目标：A 机跑 Ollama，B 机的客户端/Agent 通过 B 机 `127.0.0.1:11434` 使用它，不开放 A 的
11434 到局域网。

## A 机（服务宿主）

1. `services.json` 里给 Ollama 加 `interface.mesh`：

```jsonc
{
  "id": "ollama",
  "name": "Ollama",
  "group": "local",
  "tier": "normal",
  "interface": {
    "version": 1,
    "lifecycle": {
      "status": {"probe": {"kind": "http", "url": "http://127.0.0.1:11434/api/tags", "ok": [200]}},
      "start": {"kind": "exe", "exe": "C:/Users/Public/ollama/ollama.exe", "args": ["serve"]},
      "restart": {"kind": "exe", "exe": "C:/Users/Public/ollama/ollama.exe", "args": ["serve"]},
      "stop": {"kind": "kill_port", "port": 11434}
    },
    "mesh": {"expose": true, "target": "127.0.0.1:11434", "port": 11434, "protocol": "tcp"}
  }
}
```

2. `python tools/validate_services.py --config services.json` 应通过。
3. 开启网络入口（HTTPS），创建与 B 相同的账号。

## B 机（消费端）

1. 开启网络入口，创建与 A 相同的账号（用户名 + 口令都一致）。
2. 等 A 出现在「账号与节点」，端口表出现 `stub`/`ollama` 对应的本地端口（默认 11434）。
3. 指向本地端口：

```powershell
$env:OLLAMA_HOST = "http://127.0.0.1:11434"
ollama list
```

## 验收

- 断开 A 的 Ollama：B 的本地端口仍在，但请求失败；A 面板显示服务 down。
- 起回 Ollama：B 无需重新配置，下一轮轮询后恢复。
- 把 B 的口令改成与 A 不同：B 变成只读，端口表把该服务撤掉。
