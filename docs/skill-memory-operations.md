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

## 任务描述与用户约束

外部 Agent 在执行前按 [任务上下文协议](../src/main/外置angent-skill配置/references/task-context.md) 提交脱敏摘要和用户明确给出的约束。调用 `run_skill.py report-task` 或 `POST /v1/events/task-context` 后，记录以 `RECEIVED` 状态进入 H2。宿主令牌可以读取 `GET /v1/events/task-context/{id}`，管理员可以从 `GET /v1/memory-admin/task-contexts/{id}` 排查。脚本提交的上下文只是任务声明，模型请求和工具结果来自宿主运行事件。

宿主将返回的 `taskContextId` 写入 `TASK_STARTED`，在 `TASK_COMPLETED.constraintChecks` 中填写每个约束的 `constraintId`、`outcome` 和可核对的 `evidenceRef`。例如 `{"constraintId":"c1","outcome":"PASSED","evidenceRef":"run:output"}`。证据引用必须来自同一轨迹的工具参数、成功工具结果或最终输出。无法判定时用 `UNKNOWN`。相同上下文只可绑定一个根任务。用户调整约束后，新运行引用新上报的上下文。

平台拒绝含敏感内容或未知字段的摘要。实际输入、模型消息、工具参数和工具返回原文留在宿主的受控存储。每条硬性约束均通过检查后，轨迹才计入带约束的样本。能取得平台执行回执且运行只有一次文本工具调用时，平台会用实际输入和结果复核换行约束。两个回放组使用同一组约束。对包含硬性换行要求的候选，留出回放需覆盖相反的要求。有经验组违反任一硬性约束时，报告无法用于发布。

外部 Agent 在本轮结束后使用 `report-decision` 向 `POST /v1/events/decision-summary` 提交脱敏的动作、可观察依据和结果，由提交任务上下文的同一令牌写入。摘要保存在 H2，管理员读取时可查看宿主轨迹引用是否匹配以及相关轨迹是否已撤回。摘要供内部审核参考，离线学习和发布继续采用宿主证据及平台回执。 [决策摘要协议](../src/main/外置angent-skill配置/references/task-context.md#决策摘要)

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

## 按任务描述检索

设置 `SKILL_MEMORY_ENABLED=true` 和 `SKILL_MEMORY_VECTOR_STORE_PROVIDER=qdrant` 后，Skill Platform 复用已有 Qdrant 实例，在默认的独立集合 `skill_memory_published_bge_m3_v1` 中索引已发布经验。H2 保存轨迹、回放报告、候选、正式版本和索引任务。检索先从 Qdrant 获取候选 ID，再查 H2 核对发布状态、来源证据和能力版本。

| 配置 | 用途 |
| --- | --- |
| `QDRANT_HOST`、`QDRANT_GRPC_PORT`、`QDRANT_USE_TLS`、`QDRANT_TIMEOUT` | 复用 Qdrant 实例的 gRPC 连接，默认 `localhost:6334` |
| `SKILL_MEMORY_QDRANT_API_KEY` | 优先使用 Skill Memory 专用密钥，也可沿用 `QDRANT_API_KEY` |
| `SKILL_MEMORY_QDRANT_COLLECTION` | 独立集合名，默认 `skill_memory_published_bge_m3_v1` |
| `SKILL_MEMORY_EMBEDDING_URL`、`SKILL_MEMORY_EMBEDDING_MODEL`、`SKILL_MEMORY_EMBEDDING_KEY` | Embedding 接口的完整 URL、模型名和密钥。也可沿用 `SKILL_EMBEDDING_URL`、`SKILL_EMBEDDING_MODEL`、`GJLD_EMBEDDING` |
| `SKILL_MEMORY_QDRANT_DIMENSION`、`SKILL_MEMORY_QDRANT_DISTANCE` | 默认 `1024` 和 `COSINE`。索引、查询使用同一个 Embedding 模型 |
| `SKILL_MEMORY_VECTOR_MIN_SCORE` | Qdrant 相似度门槛，默认余弦分数 `0.45`，可按实际任务样本校准 |

发布、停用和启用时，H2 在同一事务记录索引任务。后台重试失败任务，分批补建已有发布版本，并定期核对 Qdrant 中的索引点。有效发布版本的索引点缺失时会自动补建，已撤销证据或能力失效的索引会被清理。管理员可用 `POST /v1/memory-admin/vector-index/rebuild` 重新排队。更换 Embedding 模型时，用新集合名建索引。Qdrant 只保存向量和公开版本定位字段，供模型生成向量的内容来自已发布的经验摘要、适用条件和操作规则。

外部 Agent 仍用读取令牌访问 Skill Platform。向 `POST /v1/memories/search-similar` 提交简短的 `query` 及当前可用能力 `allowedCapabilities`。可以附带 `intent` 或 `skill` 版本缩小检索范围。缺省 `skill` 时，搜索任务级经验。响应中的 `memory` 是正式发布内容，`score` 是向量分数，`matchType` 表示检索方式。Qdrant 或 Embedding 不可用时，提供 `intent` 的请求回退为精确检索并标记 `EXACT`，纯描述请求返回 `503`。原有 `POST /v1/memories/search` 仍按意图工作。

外部脚本示例使用简短的任务描述，避免提交业务原文或凭据。

```powershell
python $script search-memory --query '合并重复空格并去掉首尾空白' --capability text.normalize 1
```

两个检索接口都接受可选的 `requiredConstraints` 数组。平台只返回 `verifiedConstraints` 覆盖全部硬性要求的正式版本。相似检索和精确回退共用该过滤。使用脚本时为每条硬性要求传入 `--require-constraint <CODE>`。例如保留换行时传入 `--require-constraint PRESERVE_LINE_BREAKS`。旧版本可正常参与无约束检索。

## 回归

- 使用 Java 21 执行 `mvn package`。平台测试覆盖轨迹幂等、脱敏后的模型调用、离线候选生成、发布、权限和撤回。
- 执行 `python src/test/python/skill_memory_e2e.py target/skill-platform-0.1.0-SNAPSHOT.jar` 测试真实平台进程及外部脚本。添加 `--live-model` 使用部署所配模型，测试数据为合成文本。可用 `--host <本机局域网 IPv4>` 绑定临时实例并从该地址调用。
- 添加 `--qdrant` 在现有 Qdrant 实例创建隔离测试集合，验证相似召回、能力过滤、回退及旧索引点存在时的证据撤回。再加 `--live-embedding` 使用所配 Embedding 接口。
- 添加 `--task-context` 验证任务上报、约束核验、回放发布、冲突过滤和撤回。与 `--qdrant --live-model --live-embedding` 一同使用，可在真实模型和向量库上验证完整流程。
- 添加 `--live-model --document-eval` 评估合成文档问答中的工具选择。它用同一模型比较已知 ID、唯一标题、同名文档、无匹配和不适用任务的前后表现。评估结果用于检验工具序列和发布门槛。
- OpenManus 的 `SkillPlatformEndToEndTest` 验证本地模型轮次快照、事件上报、已发布 Skill 与 Connector 的双向执行。真实业务上线前使用同一模型和工具对比事先留出的任务集，记录任务正确率和工具调用变化。
