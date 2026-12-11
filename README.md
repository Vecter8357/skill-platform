# Skill Platform

接收 Agent 的任务描述、运行轨迹、决策依据和结果摘要。大模型按实际任务类型归纳可复用的 Skill Markdown，管理员确认发布后，Agent 可通过 HTTP 或 MCP 读取并在宿主中使用。

## 启动

需要 Java 21 和 Maven。运行 `mvn package` 后执行 `java -jar target/skill-platform-0.1.0-SNAPSHOT.jar`。管理台默认位于 `http://127.0.0.1:8899/`。

设置 `SKILL_MEMORY_ADMIN_TOKEN` 供管理台使用。模型读取 `ZHIPU_BASE_URL`、`ZHIPU_MODEL_NAME` 和 `ZHIPU_API_KEY`，接口为兼容 Chat Completions 的服务。本地存储默认位于 `data/skill-platform.mv.db`。

## 使用

1. 宿主上报任务、轨迹和决策摘要。
2. 平台定时归纳。管理员也可在「Skill 版本」点击「归纳待处理上报」。
3. 管理员查看草稿和来源轨迹，明确确认发布。
4. Agent 根据任务类型或描述匹配已发布 Skill，读取 Markdown，在宿主执行。

[接口与部署配置](docs/skill-memory-operations.md) · [宿主接入 Skill](src/main/外置angent-skill配置/SKILL.md)
