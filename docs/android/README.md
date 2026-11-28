# docs/android · 迁移执行记录

本目录是 Android 迁移（PR 队列）的执行证据与说明，目录内文件按 PR 拆分。

| 文件 | 用途 |
| --- | --- |
| `STATUS.md` | 当前波次、卡点、环境前置状态 |
| `briefs/` | 每个 PR 发给 owner 的自包含 brief |
| `FOUNDATION.md` | pr-101 说明与验证命令 |
| `CHANNEL.md` | pr-105 说明与验证命令 |
| `ORCHESTRATION.md` | 本轮 orchestration 记录（决策、合并、偏差） |

verdict 与命令输出放在仓库外临时目录（`%TEMP%\mozu-android-setup\verify-<id>\`），
不放仓库，避免构建产物入库。

计划文件 `docs/PLAN-ANDROID.md` 只留本地，不提交公开仓库。
