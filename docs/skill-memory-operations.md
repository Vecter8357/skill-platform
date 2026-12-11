# Skill Platform 接口与运维

## 任务收件

| 接口 | 用途 |
|---|---|
| `POST /v1/events/task-context` | 接收带 `reportId` 的任务描述及可选约束，返回 `taskContextId` |
| `POST /v1/events/trace` | 收一条轨迹事件 |
| `POST /v1/events/experience-completed` | 批量收轨迹事件 |
| `POST /v1/events/decision-summary` | 接收实际动作、决策依据与结果摘要 |

收件按报告和事件标识幂等写入，仍检查请求结构、标识和大小。宿主提交的状态、摘要、引用和业务结果作为模型材料。原始 `inputDigest` 随轨迹保存。上报内容会进入归纳模型，请由宿主选择可提交的材料。

管理台「采集记录」可查看任务、轨迹和决策。对应读取接口位于 `/v1/memory-admin`，使用管理员令牌。

## 归纳与人工发布

- `POST /v1/skill-admin/batches` 整理已收到任务结束事件的待归纳轨迹。可传 `{"legacyCandidates":["历史候选完整 ID"]}`，读取旧草稿引用的原上报。返回生成版本、旧草稿与新 Skill 的映射，以及模型未归类的来源。 也可以传 `{"traceIds":["轨迹 ID"]}` 指定任意原状态的轨迹，单批最多 32 条，以便逐批重新归纳全量上报。一次操作的各批次可复用同一个 `reprocessId`，失败重试沿用该编号。
- `GET /v1/skill-admin/versions` 查看归纳草稿、已发布版本和来源轨迹。
- `POST /v1/skill-admin/versions/{id}/{version}/publish` 接受管理员的 `{"confirmed":true}`。
- 定时归纳间隔默认一天，由 `SKILL_MEMORY_BATCH_INTERVAL_MS` 配置。常规批次大小默认 12，收件等待时间默认 600 秒，可用 `SKILL_MEMORY_BATCH_SIZE` 和 `SKILL_MEMORY_SETTLE_DELAY` 调整。

## Agent 取用 Skill

- `GET /v1/skills` 列出每种任务类型的最新已发布版本。
- `POST /v1/skills/match` 可传 `intent`、`query` 或 `taskContextId`。优先按任务类型精确匹配，描述匹配由模型从已发布目录选择。
- `GET /v1/skills/{id}/versions/{version}` 返回版本与 Markdown 内容。追加 `/content` 可直接取 Markdown。
- MCP 提供 `skill_match`、三个上报工具以及 `skill://{id}/versions/{version}` Markdown 资源。

## 验证

运行 `mvn test` 和 `python -m unittest discover -s src/test/python`。
