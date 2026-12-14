# Skill Platform
[安装提示词](docs/InstallationPrompt.md)

***本项目奔着蒸馏模型加蒸馏人类的方向去的（笑话），实际只是为了如何让智障模型稍微聪明点的方向***
- Skill Platform 从通过业务校验的成功任务中自动学习经验，离线归纳模型如何选择工具、传入参数、安排执行顺序和验证结果。经验经回放验证与人工审核后发布，外部 Agent 可按任务检索并复用。平台也支持发布、匹配和执行可复用的 Skill。
  通过给外部任意Agent增加指定skill和Python脚本，即可远程总结学习归纳方法论
-接收 Agent 的任务描述、运行轨迹、决策依据和结果摘要。大模型按实际任务类型归纳可复用的 Skill Markdown，管理员确认发布后，Agent 可通过 HTTP 或 MCP 读取并在宿主中使用。

[从任务轨迹到可复用 Skill](docs/skill-reuse.md)介绍现有流程、样本分析和改进顺序。[跨 Agent 试用记录](docs/skill-reuse-evaluation.md)包含两份候选 Skill、模拟任务和评分表。

第一阶段已实现 [P0-A、P0-B 和 P1](docs/stage-one.md)。四份改造设计依次覆盖 [P0 采集与验收](docs/skill-reuse-p0.md)、[P1 规则归纳](docs/skill-reuse-p1.md)、[P2 检索与使用](docs/skill-reuse-p2.md)、[P3 评估与回滚](docs/skill-reuse-p3.md)。P2 和 P3 留待试点数据分析。

[两条独立接入路径](docs/agent-channels.md)区分现有实测能力和改造目标。[宿主兼容与验收](docs/agent-hosts.md)列出 TRAE、WorkBuddy、dsh、Pi、Claude 和 Cursor 的上报条件。

## 启动

需要 Java 21 和 Maven。运行 `mvn package` 后执行 `java -jar target/skill-platform-0.1.0-SNAPSHOT.jar`。管理台默认位于 `http://127.0.0.1:8899/`。

启动前设置 `SKILL_MEMORY_ADMIN_TOKEN` 供管理台使用。多宿主试点为不同数据来源分配 `SKILL_AGENT_TOKENS`，客户端只持其中一个。模型读取 `ZHIPU_BASE_URL`、`ZHIPU_MODEL_NAME` 和 `ZHIPU_API_KEY`，接口为兼容 Chat Completions 的服务。本地存储默认位于 `data/skill-platform.mv.db`。

## 使用

1. 任选 Python `begin-turn` 或 MCP `turn_begin` 登记并获取已发布建议。执行后用 `finish-turn` 或 `turn_finish` 提交结果和可用依据。
2. 平台定时归纳。管理员也可在「Skill 版本」点击「归纳待处理上报」。
3. 管理员在「采集记录」复核来源，在「Skill 版本」逐条核对动作、回退依据后确认发布。「数据概览」按宿主、通道和版本展示采集与使用情况。
4. Agent 根据任务类型或描述匹配已发布 Skill，读取 Markdown，在宿主执行。

[接口与部署配置](docs/skill-memory-operations.md) · [宿主接入 Skill](src/main/外置angent-skill配置/SKILL.md)
