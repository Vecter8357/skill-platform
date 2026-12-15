# P2 · 让 Agent 找到并正确使用 Skill

[上一步 P1 规则](skill-reuse-p1.md) · [流程总览](skill-reuse.md) · [下一步 P3 评估](skill-reuse-p3.md)

**交付目标**　输入同一个任务，HTTP、MCP 和 Python 客户端能解释为什么推荐某个版本、是否缺少必要条件，以及宿主应该执行哪条分支。本文中的推荐接口为新增设计。

## 1. 保留精确查询，另加任务推荐

对[普通宿主](agent-channels.md)，推荐在 `begin-turn` 或 `turn_begin` 内部完成。调用者只传已知信息，取得短说明和版本。下表的独立推荐接口面向有能力管理完整上下文的宿主。两种入口共用同一决策逻辑。纯 MCP 通过工具即可读正文，不支持 Resources 时使用 `skill_read` 分段读取。普通工具目录无需同时暴露完整的高级接口。

[MemoryController.match](../src/main/java/com/melon/skill/memory/MemoryController.java) 当前精确命中即返回，外部工具也依赖数组格式。保留 `POST /v1/skills/match` 和 `skill_match`。需要兼容判断的新客户端使用以下入口，三者调用相同的 `SkillRecommendationService`。

| 入口 | 建议名称 |
|---|---|
| HTTP | `POST /v1/skills/recommend` |
| MCP | `skill_recommend`，参数与 HTTP 相同 |
| Python | `run_skill.py recommend-skills`，标准输入接收请求 JSON |

请求示例中故意保留了过时的修改类意图。宿主在匹配前从本次用户要求与当前能力构建任务信息，后续在 P0 原样记录已确认的目标和约束。

```json
{
  "intent": "edit-document",
  "query": "仅从附件提取实际维护起止时间，只返回两项，缺项填 NA。",
  "taskProfile": {
    "operation": "READ",
    "deliverable": "EXTRACT_FIELDS",
    "sourceKind": "ATTACHMENT"
  },
  "constraints": [
    {"id":"c1","level":"REQUIRED","code":"ATTACHMENT_ONLY"},
    {"id":"c2","level":"REQUIRED","code":"RETURN_RESULT_ONLY"}
  ],
  "availableInputs": ["source", "target", "fields"],
  "capabilities": ["document.read", "document.read-layout"]
}
```

建议响应只给选择依据和可定位的版本。取正文继续使用已有 HTTP/MCP 版本接口，宿主按需加载。

```json
{
  "decision": "MATCH",
  "matchId": "match-window-1",
  "reasonCodes": ["INTENT_CONFLICT", "GOAL_MATCH", "REQUIRED_SUPPORTED"],
  "candidate": {
    "id": "extract-document-fields",
    "version": 2,
    "title": "从指定材料提取字段",
    "ruleIds": ["locate-fields", "recover-columns"],
    "resource": "skill://extract-document-fields/versions/2"
  },
  "missingInputs": [],
  "missingCapabilities": []
}
```

## 2. 用什么顺序作选择

1. **确定任务信息。** 允许另传 `taskContextId`。按 [MemoryTaskInbox](../src/main/java/com/melon/skill/memory/MemoryTaskInbox.java) 的归属查摘要与约束。显式 `query` 可补充描述，不能删除上下文的 REQUIRED。要求冲突时返回 `NEED_INPUT`。外部身份无法读取或记录不存在时统一返回 404，不在缺少已声明约束的情况下静默重试。匿名上报使用共享 `public`，不能据此证明个人身份。
2. **取当前公开候选。** 先用已发布目录，P3 上线后用当前生效指针。按 `taskType`、经审核别名、标题、目标和交付物查找。类型精确命中只提高相关性。旧版没有结构化规格时，保留原版查询入口，推荐接口返回未评估状态，不把缺字段解释为支持全部约束。
3. **检查硬条件。** 操作、交付物、来源或排除条件明确冲突时剔除。所有 REQUIRED 必须有已审核的兼容声明。未知约束或未知能力不得推定满足。只使用结构化信息执行硬过滤，描述出现矛盾或目标不明时交宿主核实。偏好只影响排序。分支能力不能误当作全局必需能力。
4. **比较剩余候选。** 先比较目标与交付物，再比较输入是否齐全、偏好满足数，最后参考别名与意图。含糊表述可让模型在已通过检查的短目录中选一个 ID 或返回无匹配。模型只能看到脱敏描述和候选摘要，返回 ID 必须在候选内。不能靠排序分数抵消权限冲突。输出前重新核实版本仍生效。
5. **决定如何返回。** 能确定目标且条件齐全时返回一个版本。两个候选需要不同授权而目标仍不清楚时，列出能区分的最小信息。没有可用候选则允许宿主自行处理。任务推荐本身不能授权读取额外材料或执行写操作。

### 建议的结果约定

| HTTP 与 decision | 典型条件 | 宿主下一步 |
|---|---|---|
| 200 `MATCH` | 目标一致，必要条件满足 | 读取指定版本，按当前事实判断规则条件 |
| 200 `NEED_INPUT` | 目标不清、缺来源、能力未声明或硬要求相互冲突 | 先检查当前上下文和工具清单，仅在无法自行消除歧义时向用户澄清 |
| 200 `NO_MATCH` | 没有兼容目标，明确缺少必需能力，或仅有无法评估的旧版 | 返回原因码和缺失项。宿主在原授权内自行处理，不能降低硬约束 |
| 400 / 404 | 字段无效，或引用的上下文不可用 | 修正报文或核对原身份。避免将请求错误记为召回失败 |
| 503 | 需要模型消歧但服务不可用 | 记录依赖异常。已有确定性唯一匹配时无须调用模型 |

`capabilities` 省略表示未知，空数组表示确认没有可用能力。能力名和版本由宿主映射到真实工具，不能让模型编造。需要特定版本时在能力词表中单独声明兼容范围，未确认版本时不自动套用。缺少必要输入时，`candidate` 可提供摘要以便补齐，但只有 `MATCH` 进入使用流程。

## 3. 让读取发生在规划前，让检查发生在交付前

在[外置协议](../src/main/外置angent-skill配置/SKILL.md)中把“按 Markdown 操作”落实为以下判断，供不同宿主实现。

| 使用阶段 | 以维护窗口任务为例 |
|---|---|
| 读取 | 检查返回的 ID、版本和目标。若指定版本已撤下，丢弃缓存并重新推荐一次。不要无限重试 |
| 映射 | 把本地 PDF 解析或表格读取能力映射到 `document.read`，版面查看映射到 `document.read-layout`。不要求工具恰好同名 |
| 选择 | 先用 `locate-fields`。只有列对齐丢失才进入 `recover-columns`。此时缺少版面能力就报告无法核实，不能改查外部来源 |
| 校验 | 比对目标行、实际起止两列和输出格式。原表明确为空时可填 NA，无法读取时不能假装该单元格为空 |
| 记录 | 记下 `matchId`、确切版本、采用和跳过的规则、原因及实际效果。只有获取了候选的请求才计入候选采用率 |

## 4. 开发与回归

- **P2.1 共用筛选逻辑。** 新增 `SkillRecommendationService`、`CompatibilityPolicy`，复用 `AgentSkills`、`MemoryModel`。把当前检索请求、目录元数据和决策结果分开，便于用模拟目录测试。新增 `skill-match` 决策记录，仅保留短期关联所需的身份范围、版本、原因码和策略版本，避免复制任务原文。
- **P2.2 三端接入。** [McpServerController](../src/main/java/com/melon/skill/mcp/McpServerController.java) 同步工具清单和参数定义，Python 增加命令与错误处理。已配置身份的任务上报、回查和推荐使用同一身份。`app.js` 增加管理员试匹配，显示过滤原因，演练记录排除在日常统计之外。
- **P2.3 先做对照。** 固定同一已审目录，用模拟请求同时跑旧匹配与新推荐，仅记录差异。首批只给试点宿主启用新命令。老服务不支持新接口时允许旧查询，但必须由宿主重新核对限制，无法判断时跳过。

| 测试 | 必须观察到的行为 |
|---|---|
| 意图为修改，目标明确只读提取 | 修改类候选被排除。若提取类候选存在且兼容，则返回提取类 |
| 同义改写、换工具名、意图为 `agent-task` | 能力映射一致时得到同一目标版本 |
| 限定仅附件，候选强依赖知识库 | 无论名称多相近均不推荐该候选 |
| 只有普通读取能力 | 清晰表格可继续。丢列时不伪造缺失值 |
| 请求缺字段、多个同名来源、硬性约束冲突 | 标明需要补充或确认的信息，不暗选第一个 |
| 他人上下文、模型选择目录外 ID、模型超时 | 不泄露上下文，不返回未授权候选，依赖故障单独计数 |
| HTTP、MCP、Python 各执行相同输入 | 除请求标识外，决定、版本和原因一致。旧接口仍返回原数组结构 |
