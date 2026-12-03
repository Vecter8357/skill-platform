# Skill Memory 部署与联调

## 启用与授权

平台默认关闭 Skill Memory。测试或部署时设置 `SKILL_MEMORY_ENABLED=true`，为 `SKILL_MEMORY_HOST_TOKEN`、`SKILL_MEMORY_SCRIPT_TOKEN`、`SKILL_MEMORY_READER_TOKEN` 和 `SKILL_MEMORY_ADMIN_TOKEN` 配置不同的服务令牌。客户端通过 `Authorization: Bearer …` 发送与角色对应的令牌。启用后，旧管理接口也要求管理员令牌。接入方可读取发布目录和执行已发布的只读 Skill，运行详情限本次提交所用的令牌读取。

安全检查和经验归集走配置中的 OpenAI 兼容 `/chat/completions`。模型名称、服务地址和超时通过 `ZHIPU_MODEL_NAME`、`ZHIPU_BASE_URL`、`ZHIPU_TIMEOUT` 配置，认证使用 `LINSHICHE_API_KEY`。温度为 `0.0`。图片配置独立保留，文本批处理只调用聊天接口。模型收到脱敏结构、字段类型、能力版本和临时证据编号。实际业务输入、输出及完整对话保留在来源系统或平台原有运行记录。

## 采集和上报

- OpenManus 侧启用 `SKILL_PLATFORM_ENABLED=true`，配置平台地址和宿主令牌，并在 `skill-platform.agent-intents` 中登记允许采集的 Agent 及意图。模型请求、供应商返回、运行时实际派发的工具调用及其参数与结果写入 `skill-platform.memory.trace-directory`，默认保留 7 天。部署时把该目录设为仅运行账号和内部管理员可读。
- Python 侧设置平台地址和脚本令牌，使用仓库中的 `run_skill.py`。脚本提交 Skill 运行时在请求体设置 `trace`，并使用同一脚本令牌发送尝试、平台关联 ID 和执行观测。平台只接收提交时绑定到对应任务的执行回执作为证据。待投递事件默认保存在用户目录下的 `.skill-platform/trace-outbox`，可用 `SKILL_MEMORY_OUTBOX` 改变目录，用 `flush-script-trace` 重试投递。
- 外部宿主可直接向 `POST /v1/events/trace` 逐条上报，也可以把一组事件发给 `POST /v1/events/experience-completed`。使用脚本辅助时，将事件或事件数组以 JSON 传入 `python run_skill.py host-trace`，并设置宿主令牌。调用 `host-trace --flush-only` 重试宿主的本地队列。

外部宿主在任务开始生成 `traceId` 与 `rootRequestId`，每次调用 Skill 前生成 `invocationId`，把这些值和同一意图传给执行脚本。每条轨迹由单一宿主生产者从 1 起连续上报 `sequence`，投递重试沿用原 `eventId`。每轮模型请求和响应成对记录，响应声明的每个 `toolCallId` 对应同轮的一条工具结果。结束事件中的 `expectedInvocations` 声明应关联的脚本回执。`inputDigest` 对业务输入的 UTF-8 规范 JSON 计算 SHA-256，十六进制小写，递归排序对象字段并保留数组顺序。训练和回放使用同一摘要口径。

OpenManus 在 `skill-platform.memory-validators` 中为每种意图配置校验器，Skill Platform 在 `skill-platform.memory.validators` 中登记同一标识。内置 `text-normalize-v1` 核对工具参数、规范化结果和最终答案。`document-citations-v1` 校验答案 JSON 中的 `citations[].sourceId` 和 `citations[].quote` 是否能在成功工具结果的 `sourceId` 和 `content` 中逐字找到。接入新意图可注册实现 `SkillTaskValidator` 的 Spring Bean。缺少校验器、校验失败或校验异常的轨迹可供内部排查，其数据不会进入候选。

| 事件类型 | 主要 `data` 字段 |
| --- | --- |
| `TASK_STARTED` | `inputDigest`、`inputFields`、`memoryVersions` |
| `MODEL_REQUEST` | `round`、`inputRef`、`tools` |
| `MODEL_RESPONSE` | `round`、`outputRef`、`successful`、`toolCalls`、`toolNames`。无工具时提供空数组和空对象 |
| `TOOL_RESULT` | `round`、`toolCallId`、`modelToolName`、`capabilityId`、`capabilityVersion`、`successful`、`invocationId`、字段类型与参数来源 |
| `TASK_COMPLETED` | `status`、`validated`、`validator`、`expectedInvocations` |

事件顶层还应包括 `eventId`、`traceId`、`rootRequestId`、`producerId`、`sequence`、`intent` 和 `type`。引用采用来源系统生成的短标识。字段类型使用 `STRING`、`NUMBER`、`BOOLEAN`、`OBJECT`、`ARRAY` 或 `NULL`。

## 批处理、发布和停用

1. 通过 `POST /v1/memory-admin/batches` 手动开始批处理，或等待调度。默认间隔一天，事件最后更新后默认等待 60 秒再合并，默认累计三个独立样本。管理方可通过 `GET /v1/memory-admin/batches` 查看运行和收件状态。
2. 用 `GET /v1/memory-admin/candidates` 审核候选，按下节提交两组留出回放。取得通过的报告后，向 `POST /v1/memory-admin/candidates/{id}/publish` 提交 `{"replayPassed":true,"evaluationRef":"报告返回的 id"}`。首次发布会重新核对回放轨迹版本、来源有效性和能力版本。
3. 外部 Agent 调用 `POST /v1/memories/search`。任务级查询提供 `intent` 和 `allowedCapabilities`，每项包含 `id` 和 `version`。Skill 级查询加上 `skill: {"id":"…","version":1}`。检索返回发布版本的规则和验证方法。
4. 用 `POST /v1/memory-admin/memories/{id}/versions/{version}/disable` 停用，用 `activate` 恢复仍满足条件的旧版本。宿主通过 `POST /v1/memory-feedback` 提交默认的 `OUTCOME` 反馈，失败反馈也只记录本次结果。确认源证据有误时，由管理员发送 `kind=SOURCE_INVALIDATED` 并提供 `memoryId`、`version`、`traceId` 等反馈字段，或调用 `POST /v1/memory-admin/traces/{id}/revoke`。被撤销证据关联的经验随即退出召回。同一根任务的成功重试保留已使用的证据快照。

由旧完成事件生成可执行 DAG Skill 的入口与 Memory 轨迹入口独立。自动总结出的经验通过 Memory 发布，不直接转换成可执行工具。具有真实 DAG、参数绑定和能力契约的任务可以继续使用现有 Skill 学习和发布流程。

## 留出回放

1. 准备未参与候选总结的独立输入，至少各含一个适用和不适用任务。固定模型配置、工具版本、业务校验器和期望工具序列。对每个输入运行两次。`BASELINE` 使用原始上下文，`WITH_MEMORY` 额外注入待审核经验。每次分配唯一轨迹。
2. 宿主按正常事件协议上报两组实际运行。在 `TASK_STARTED` 附加 `candidateId`、`replayMode`、`model`、`toolsetDigest`，并在 `TASK_COMPLETED` 记录宿主测量的 `durationMillis` 及业务校验结果。两组的 `inputDigest`、`model` 和 `toolsetDigest` 必须相同。若用 Python 执行平台 Skill，填写 `invocationId` 并提供关联的平台回执。带回放标记的轨迹不会进入训练样本池。
3. 向 `POST /v1/memory-admin/candidates/{id}/replay` 提交用例数组，每项形如 `{"fixtureId":"held-out-text","applicable":true,"baselineTraceId":"run-a","memoryTraceId":"run-b","expectedTools":["text.normalize"]}`。平台校验留出输入和两条轨迹，并从记录计算通过数、工具选对数、调用及失败次数和耗时。至少一个适用用例须验证成功且工具序列正确，适用用例不得出现业务校验、工具选择或失败调用的回退，不适用用例须符合期望且无失败工具调用。业务校验由持宿主令牌的接入方执行。

升级时同步部署平台、宿主上报代码和 Python 脚本。旧发布版本仍可读取，首次发布需要使用新版回放格式。升级前已入库候选若缺少输入摘要，应以新版轨迹重新生成。

## 回归

- 使用 Java 21 执行 `mvn package`。平台测试覆盖轨迹幂等、脱敏后的模型调用、离线候选生成、发布、权限和撤回。
- 执行 `python src/test/python/skill_memory_e2e.py target/skill-platform-0.1.0-SNAPSHOT.jar` 测试真实平台进程及外部脚本。添加 `--live-model` 使用部署所配模型，测试数据为合成文本。可用 `--host <本机局域网 IPv4>` 绑定临时实例并从该地址调用。
- 添加 `--live-model --document-eval` 评估合成文档问答中的工具选择。它用同一模型比较已知 ID、唯一标题、同名文档、无匹配和不适用任务的前后表现。评估结果用于检验工具序列和发布门槛。
- OpenManus 的 `SkillPlatformEndToEndTest` 验证本地模型轮次快照、事件上报、已发布 Skill 与 Connector 的双向执行。真实业务上线前使用同一模型和工具对比事先留出的任务集，记录任务正确率和工具调用变化。
