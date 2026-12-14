# 部署 Skill Platform 接入包

## Python 宿主

1. 从当前项目的 `src/main/外置angent-skill配置` 复制 `SKILL.md`、`run_skill.py` 与 `references/` 到宿主已授权的 Skill 目录下，保留相对结构。不要复制队列或缓存。脚本仅用 Python 3 标准库。
2. 在宿主环境显式设置 `SKILL_PLATFORM_URL`，本机试点示例为 `http://127.0.0.1:8899/v1`。按部署要求设置 `SKILL_AGENT_TOKEN`。令牌由宿主注入，避免写入提示、脚本和仓库。只读安装位置需要另设可写的 `SKILL_MEMORY_OUTBOX`。
3. 在包目录运行 `python -X utf8 run_skill.py --help`，应看到 `begin-turn`、`finish-turn`、`turn-status`、`read-skill`。此命令不联网。
4. 需要每轮触发时，在宿主允许范围内配置任务开始和结束回调，或将此流程设为显式任务规则。用已获准的测试材料核对开始、收尾和查询回执。

## MCP 宿主

在宿主的 HTTP MCP 配置中填入部署方提供的 `/mcp` 地址，本机示例为 `http://127.0.0.1:8899/mcp`。已启用认证时由宿主配置 Agent 的 Bearer 令牌。初始化后确认工具列表包含 `turn_begin`、`turn_finish`、`turn_status`、`skill_read`。按相同的短报文流程完成测试。该路径无需安装 Python 接入包。

两条路径都由管理员在平台独立审核和发布。禁止将管理员令牌交给普通 Agent。宿主禁止联网、执行脚本或使用远程工具时，记录具体缺失能力，继续用户任务。
