# Skill Platform 接口与运维

## 第一阶段简报与审核

详见[第一阶段操作说明](stage-one.md)。新接入用 `POST /v1/turns/begin`、`finish`、`status` 和 `skill`，或分别用 MCP 的 `turn_begin`、`turn_finish`、`turn_status`、`skill_read`。对普通 Agent 仅配置 `SKILL_AGENT_TOKEN`。管理台使用独立的 `SKILL_MEMORY_ADMIN_TOKEN`，服务端不再内置密钥。

## 兼容原有任务收件

| 接口 | 用途 |
|---|---|
| `POST /v1/events/task-context` | 接收带 `reportId` 的任务描述及可选约束，返回 `taskContextId` |
| `POST /v1/events/trace` | 收一条轨迹事件 |
| `POST /v1/events/experience-completed` | 批量收轨迹事件 |
| `POST /v1/events/decision-summary` | 接收实际动作、决策依据与结果摘要 |

收件按报告和事件标识幂等写入，仍检查请求结构、标识和大小。原始事件保留在平台。进入模型的材料按字段选取，调用编号按来源转换为局部编号。由宿主先确认共享范围。

管理台「采集记录」可查看任务、轨迹和决策。对应读取接口位于 `/v1/memory-admin`，使用管理员令牌。

## 归纳与人工发布

- `POST /v1/skill-admin/batches` 整理已收到任务结束事件的待归纳轨迹。可传 `{"legacyCandidates":["历史候选完整 ID"]}`，读取旧草稿引用的原上报。返回生成版本、旧草稿与新 Skill 的映射，以及模型未归类的来源。 也可以传 `{"traceIds":["轨迹 ID"]}` 指定任意原状态的轨迹，单批最多 32 条，以便逐批重新归纳全量上报。一次操作的各批次可复用同一个 `reprocessId`，失败重试沿用该编号。
- `GET /v1/skill-admin/versions` 查看归纳草稿、已发布版本和来源轨迹。
- `POST /v1/skill-admin/versions/{id}/{version}/publish` 旧稿接受管理员的 `{"confirmed":true}`。结构化草稿还需审核摘要、审核人、逐条动作及回退依据，见[发布示例](stage-one.md#审核与发布)。
- 定时归纳间隔默认一天，由 `SKILL_MEMORY_BATCH_INTERVAL_MS` 配置。常规批次大小默认 12，收件等待时间默认 600 秒，可用 `SKILL_MEMORY_BATCH_SIZE` 和 `SKILL_MEMORY_SETTLE_DELAY` 调整。

## Agent 取用 Skill

- `GET /v1/skills` 列出每种任务类型的最新已发布版本。
- `POST /v1/skills/match` 可传 `intent`、`query` 或 `taskContextId`。优先按任务类型精确匹配，描述匹配由模型从已发布目录选择。
- `GET /v1/skills/{id}/versions/{version}` 返回版本与 Markdown 内容。追加 `/content` 可直接取 Markdown。
- 旧版 MCP 还提供 `skill_match`、三个上报工具以及 `skill://{id}/versions/{version}` Markdown 资源。

## 验证

运行 `mvn test` 和 `python -m unittest discover -s src/test/python`。

运行 `mvn "-Dchannel.python=python" test` 可一并验证 MCP 独立收件及关闭 MCP 后的真实 Python 脚本投递。默认不传该属性时跳过 Python 进程用例。详见[双通道测试范围](agent-channels.md)和[宿主验收条件](agent-hosts.md)。
