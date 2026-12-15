# P0 · 采集与验证一次任务的结果

> 本文记录改造前的分析和目标设计。第一阶段已交付的字段、审核条件、试算结果及限制以[第一阶段操作说明](stage-one.md)为准。

[流程总览](skill-reuse.md) · [下一步 P1 归纳规则](skill-reuse-p1.md)

**交付目标**　管理员打开一条轨迹，可以判断交付物是否通过验收、哪个动作改变了结果、哪些内容仍不确定。下文保留原设计。

## 1. 先把三种结果分开

以“仅从附件提取实际维护时间”为例。第一次读文本成功，却丢失了空列。第二次读取原表版面后确认实际结束为空。只有比对目标行、字段含义、来源和输出格式后，才能判断任务是否完成得正确。

| 层级 | 记录什么 | 谁来判断 |
|---|---|---|
| 工具 | `TOOL_RESULT.successful`、能力、版本、字段类型、观察结果 | 宿主记录调用结果。成功也可伴随 `COLUMN_ALIGNMENT_LOST` |
| 运行 | `TASK_COMPLETED.status` | 沿用完成、失败、取消、等待审批四种状态 |
| 业务 | 每项检查的对象、标准、结果、检查器版本及可复查引用 | 宿主在本地验收。平台核对来源、引用和覆盖范围，无法验证时保留不确定性 |

**事件、尝试、业务任务分开计数。** 重投同一报文保留 `reportId/eventId/traceId`。重新执行使用新 `traceId` 和独立报告 ID，沿用同一 `rootRequestId`。独立任务使用新的根 ID。根 ID 缺失时按轨迹保留并标注独立性未知，同样的输入摘要只提示可能重复。

## 2. 客户端怎样采集

**先定最低要求。** [两种通道](agent-channels.md)均支持的设计目标是开始给出摘要，结束给出本轮标识、状态、结果，可选一条实际动作与依据。下面的完整检查报文适用于能够提供调用关联和独立验收的宿主。实施时由服务端将两种输入转为统一材料。摘要缺少工具记录时不生成模拟轮次，纯 MCP 客户端无需运行本地脚本。

**P0-B 交给 P1 时分开判断两件事。** 一是有没有具体的方法可提炼，二是这个方法有没有通过独立验证。即使验收通过，只有结果也无法还原做法。没有独立验收时，有依据的动作仍可交给 P1 形成待审规则。见 [P1 的简报处理示例](skill-reuse-p1.md#简报如何完成归纳)。

保留 [任务上下文与决策摘要 v1](../src/main/外置angent-skill配置/references/task-context.md) 的严格字段校验。下列是拟增加的 `report-turn` 字段片段，使用时合并到[完整示例](skill-reuse.md)的整轮对象，沿用其中的 `taskReport`、`rounds`、`decisions`、`outcome`。这里假定测试宿主另有标准答案并已实际完成校验。

```json
{
  "traceId": "example-window-1",
  "rootRequestId": "example-window",
  "status": "COMPLETED",
  "taskProfile": {
    "operation": "READ",
    "deliverable": "EXTRACT_FIELDS",
    "sourceKind": "ATTACHMENT"
  },
  "observations": [
    {"callId":"r1-call-1","code":"COLUMN_ALIGNMENT_LOST"},
    {"callId":"r2-call-1","code":"COLUMN_CONFIRMED","respondsTo":"r1-call-1"}
  ],
  "verification": {
    "validator": "field-extraction-fixture-v1",
    "evidenceRef": "check-window-1",
    "checks": [
      {"id":"target-row","result":"PASS"},
      {"id":"actual-fields","result":"PASS"},
      {"id":"missing-value","result":"PASS"},
      {"id":"c1","result":"PASS"},
      {"id":"c2","result":"PASS"}
    ]
  }
}
```

- [run_skill.py](../src/main/外置angent-skill配置/run_skill.py) 的 `turn_report` 把 `taskProfile` 放入 `TASK_STARTED.data`，按生成的调用 ID 把观察和关联写入对应 `TOOL_RESULT.data`，`verification` 放入 `TASK_COMPLETED.data`。这三个字段可选。新客户端保留上报原文重投，避免仅传 `taskContextId` 时依赖服务端缺失的 GET 路由。
- `c1`、`c2` 来自本次任务的 `REQUIRED` 约束，分别检查是否只使用附件、是否只输出结果。前三项由该试点的检查器定义。标准答案和原表留在宿主。没有原表或参考答案时，字段正确性应填 `UNKNOWN`。仅有输出格式校验不能通过业务验收。
- 试点检查器用独立标注的目标行和字段值比对产物，按本次要求比对空值占位符。依据完整的来源访问记录验证“仅附件”。宿主无法观察全部来源时该项为 `UNKNOWN`。不能用同一 Agent 对自己答案的评价代替独立检查。
- 在入队前筛选可共享字段。保留脱敏摘要、能力标识、字段类型、状态和短引用。排除凭据、原文、绝对路径、模型内部推理和工具正文。未配置获准的平台地址时跳过外发并提示配置，宿主继续任务。队列按地址与身份隔离，重试时不切换身份。

MCP 端由新增的 `turn_begin/turn_finish` 接收同等信息。短报文由服务端补齐关联键，具备回调的宿主可沿用 `trace_report` 追加真实观察。混合使用时由同一轮登记决定谁写开始与结束事件，补充者只写中间观察。服务端按生产者和事件标识去重。

## 3. 服务端判断哪些证据可以采用

新增 `EvidenceAssembler` 组装一次尝试，`VerificationPolicy` 按以下优先级判定。保留宿主原始声明，单独计算 `verdict` 和 `reasonCodes`。

| 顺序 | 条件 | 证据用途 |
|---|---|---|
| 1 | 无结束事件、等待审批、取消 | `INCOMPLETE`，仅描述卡点。指定轨迹重处理也遵守此规则 |
| 2 | 同级可信检查互相矛盾、引用错误、已撤回 | `REVIEW`，交人工复核 |
| 3 | 运行失败或可核验的必要检查失败 | `FAILED`，作为反例或失败边界。区分执行失败和交付错误 |
| 4 | 已完成，来源可信，任务必检项及全部 REQUIRED 检查均通过 | `VERIFIED`，可支持本次实际有证据的动作 |
| 5 | 其余情况，包括仅有旧版布尔值或无法证明检查器身份 | `UNVERIFIED`，允许形成窄范围待审建议 |

**可信来源的首版实现**　当前任务身份来自请求头，轨迹接口本身没有绑定任务所有者。先由管理员对照受控测试运行或原始验收记录确认，记录 `traceId + revision + evidenceRef + 检查项 + 复核人 + 时间`。仅报出检查器名字、提供令牌指纹或填 `validated=true` 都不自动升级。缺少受控来源的普通上报保持待核验。后续如接入受信宿主，再为 HTTP 与 MCP 共用同一身份绑定和检查器版本配置。

跨批按可信来源范围和根 ID 聚合。相同根任务先失败后通过，保留失败条件和恢复路径，正例只计一个根。不同尝试互相矛盾且无明确更正关系时转复核。未绑定来源的同名根 ID 不跨宿主合并，也不用于证明多来源支持。

## 4. 长轨迹保留哪些内容

在 [MemoryBatchProcessor.collect/modelEvents](../src/main/java/com/melon/skill/memory/MemoryBatchProcessor.java) 中，短轨迹和长轨迹都先经过相同的字段筛选。保持目前 10,000 字节作为单条事件投影的初始预算。

1. 固定保留任务目标、硬约束、结束状态、验收摘要、截断标志和证据索引。按生产者及序号定位调用。多生产者同名调用无法消歧时保留悬空引用。
2. 优先保留决策指向的调用、失败和明确关联的恢复动作。只有观察或显式关联支持时才标注恢复。相邻的成功调用只能说明发生顺序。
3. 其余重复调用按能力与结果计数。若关键证据本身超限，按决策拆分并共享同一根 ID。仍超限则标记 `EVIDENCE_TOO_LARGE`，交人工复核。被客户端 4096 事件上限截断时也需显式标注，不能声称未观察到的步骤成功。
4. 批处理输入使用局部来源和调用编号，服务端保留映射。按修订读取关联摘要，避免最近 4 份的截断掩盖旧的关键决策。新增复核或更正触发重新评估，旧结果按版本保留。

## 5. 开发拆分和验收

| 开发项 | 改动及通过条件 |
|---|---|
| P0.1 客户端与协议 | 修改 `run_skill.py`、外置 `SKILL.md` 和接入示例。重复发送无新增事件。未配置地址不投递。拒绝悬空调用引用并说明原因，旧版报文仍可收件 |
| P0.2 证据组装 | 修改 `MemoryTraceStore`、`MemoryDecisionSummaries` 与批处理。用相同决策构造短轨迹及 999 轮轨迹，两者保留相同关键引用和验收结果。自由字段不进入模型 |
| P0.3 保存与复核 | 通过 `SkillStore` 新增 `trace-evidence` 快照和 `evidence-review` 记录。快照键由轨迹、修订、复核版本、策略版本生成。管理员接口 `GET /v1/memory-admin/traces/{id}/evidence` 和 `POST /v1/memory-admin/traces/{id}/reviews` 校验管理员权限。复核绑定预期修订，过期返回 409 |
| P0.4 历史试算 | `memory.js` 显示验收、缺失项、独立根数、压缩前后证据。用只读快照离线重算，不触发模型和发布。核对 82 条轨迹、78 个不同根 ID，旧记录仅凭现有布尔值升级为 VERIFIED 的数量应为 0 |

先并行生成新旧两套材料做差异检查。切换归纳输入前记录策略版本，批次缓存键包含证据快照摘要，防止复用旧算法的结果。停用新组装时暂停新策略归纳，保留原始收件与复核记录。
