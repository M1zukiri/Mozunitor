# 示例：DSH 使用远端 LLM 端口

目标：DSH（本机）把模型请求发到远端 LLM 引擎，链路为
`远端引擎 → 远端 Mozunitor → 本机 Mozunitor → DSH`。

## 前提

- 远端节点已把 LLM 引擎（Ollama / 其他兼容 OpenAI 的服务）用 `interface.mesh.expose` 暴露；
  见 [ollama-mesh.md](ollama-mesh.md)。
- 本机 Mozunitor 已与远端用同一账号（用户名 + 口令）连接，端口表里出现对应本地端口，
  例如 `127.0.0.1:11434`。

## 改 DSH 配置

只改 DSH 的模型 base URL，指向本机端口；不要加代理、不要改引擎监听地址：

```jsonc
// DSH 配置里的模型提供方（字段名以 DSH 版本为准）
{
  "base_url": "http://127.0.0.1:11434/v1",
  "api_key": "本机或远端引擎要求的占位值"
}
```

修改前先备份 DSH 配置；改完重启 DSH 或让它重新加载配置。

## 验收

- DSH 发一次请求：本机面板的隧道表 `connections` 增加，远端面板 `mesh_tunnel_open` 审计出现。
- 停掉远端引擎：DSH 报连接失败；本机隧道状态显示上游错误，端口保留。
- 起回引擎：无需改 DSH 配置，下一次请求恢复。

## 注意

- 若 DSH 只能填 host:port（不支持路径），这正好匹配本方案（根路径）。
- 若多个远端节点都暴露同一端口，第二台会自动顺延；以本机端口表显示为准，或用覆盖端口固定。
