# 宿主轨迹接入

这是可提供完整轨迹的旧版协议。新任务可直接采用 [两步简报](../SKILL.md)。`report-turn` 可附 `taskProfile`、`observations`、`verification`。每项观察使用 `callId`、`code` 和可选的 `respondsTo` 指向已记录的前序调用。调用 ID 由客户端按实际轮次生成。验收声明使用 `validator`、`evidenceRef` 与 `checks`，每项检查使用 `id` 和 `PASS`、`FAIL` 或 `UNKNOWN` 之一作为 `result`。宿主声明还需管理员独立复核。

每条用户消息对应一条轨迹，记录宿主实际观察到的模型轮次、工具调用和结果。Agent 主动提交与宿主回调共用同一收件协议。由实际负责采集的一方完成本轮投递。

## Agent 主动上报

独立采集使用 `report-task`。业务 Skill 查找只按[逐轮协议](../SKILL.md)执行。最终回复前，将整轮 JSON 通过标准输入送入 `python -X utf8 run_skill.py report-turn`。以下示例沿用[任务上下文示例](task-context.md)的原报文，记录一次成功读取附件的工具调用。

```json
{
  "traceId": "trace-81ac",
  "taskReport": {
    "schemaVersion": 1,
    "reportId": "report-81ac",
    "intent": "document-qa",
    "task": {"summary": "从上传的变更单提取维护窗口，只返回起止时间。", "inputRef": "attachment-81ac"},
    "constraints": [
      {"id": "c1", "level": "REQUIRED", "code": "ATTACHMENT_ONLY"},
      {"id": "c2", "level": "REQUIRED", "code": "RETURN_RESULT_ONLY"}
    ]
  },
  "status": "COMPLETED",
  "rounds": [
    {"successful": true, "tools": ["read_attachment"], "calls": [{"name": "read_attachment", "successful": true}]},
    {"successful": true, "calls": []}
  ],
  "decisions": [
    {"action": "从变更单读取维护窗口。", "basis": "用户指定附件为唯一来源，附件中列出了开始与结束时间。", "toolCallId": "r1-call-1"}
  ],
  "outcome": "已返回变更单列出的维护起止时间。"
}
```

- **任务关联。** 保留本轮 `report-task` 的完整原报文，作为 `taskReport` 传入，整轮对象中省略 `taskContextId`。这样客户端通过 `POST /v1/events/task-context` 取得同一任务回执，写入 `TASK_STARTED` 并关联决策摘要。仅传 `taskContextId` 时使用 `GET /v1/events/task-context/{id}` 读取同一身份的意图。
- **轮次和工具。** `rounds` 按发生顺序填写。每轮的 `successful` 表示模型请求是否成功，`calls[].successful` 表示对应工具是否执行成功。每条调用填写实际 `name`，客户端按轮次和调用序号生成 `toolCallId`，例如第一轮第一次调用是 `r1-call-1`。已知时可附 `capabilityId`、`capabilityVersion` 或 `invocationId`。只观察到回复时填空 `calls`。完全没有可观察轮次时填 `rounds: []`。
- **输入摘要。** 已有摘要时填 64 位小写十六进制 `inputDigest`。也可以把结构化 `input` 交给客户端，它对键排序、保留数组顺序、使用紧凑 UTF-8 JSON 计算 SHA-256。同时提供两项时保留传入的 `inputDigest`。`input`、工具 `arguments` 和 `result` 的原始值留在宿主，客户端提取字段类型供上报。
- **Codex 宿主。** `report-turn --codex-session` 可在 `rounds` 为空时补充当前轮次已落盘的模型响应和工具结果。缺少输入及其摘要时，纯文本会话还可产生本轮文本的摘要。
- **结束状态。** `status` 支持 `COMPLETED`、`FAILED`、`CANCELLED`、`AWAITING_APPROVAL`。`decisions` 与 `outcome` 写本轮可观察的动作、依据和结果。业务校验结果、工具版本和回执均为可选材料。字段长度见[决策摘要](task-context.md#决策摘要)。

## 宿主回调

1. **收到消息时**，为本轮生成 `reportId` 和 `traceId`，提交任务描述。把原报文、回执和匹配到的 Skill 内容交给本轮 Agent。
2. **执行过程中**，按模型实际响应收集每轮的工具选择与结果。宿主仅看得到部分信息时，按可见记录填写。
3. **本轮结束时**，在回复前由回调提交 `report-turn`。客户端先关联任务，再按每批最多 16 条向 `POST /v1/events/experience-completed` 投递事件，有实际决策时再提交决策摘要。采用宿主逐事件上报的接入方可按下一节用 `host-trace` 和 `report-decision` 完成同一轮收件。

## 任务关联与事件

已有事件流的宿主用 `python -X utf8 run_skill.py host-trace` 从标准输入提交单条事件或事件数组。客户端把事件送到 `POST /v1/events/trace`。每条事件均提供 `eventId`、`traceId`、`rootRequestId`、`producerId`、`sequence`、`intent`、`type` 和 JSON 对象 `data`。

同一轨迹沿用相同的 `rootRequestId` 和 `intent`。整轮客户端默认以 `traceId` 作为 `rootRequestId`。宿主为每个生产者稳定分配 `eventId`，在轨迹中从 1 起为该生产者的事件递增编号。重投保留原报文、`eventId` 和 `sequence`。下表列出 `report-turn` 生成的事件及主要内容。

| `type` | `data` 的主要内容 |
| --- | --- |
| `TASK_STARTED` | 本轮 `taskContextId`、`inputFields`，以及已有的 `inputDigest` |
| `MODEL_REQUEST` | `round`、`inputRef`、本轮提供给模型的 `tools` |
| `MODEL_RESPONSE` | `round`、`outputRef`、`successful`、实际调用的 `toolCalls` 及对应 `toolNames` |
| `TOOL_RESULT` | `round`、`toolCallId`、`modelToolName`、`capabilityId`、`successful`、输入与输出的字段类型和引用 |
| `TASK_COMPLETED` | 本轮 `status`，以及宿主提供的可选结果引用、耗时或检查结果 |

独立上报事件时，将 `report-task` 返回的 `taskContextId` 写入 `TASK_STARTED.data`。本轮结束时发送 `TASK_COMPLETED`，再用 `report-decision` 将结果和决策依据关联到同一任务及轨迹。整轮生成器最多保留 4096 条事件。若下一模型轮次会超出事件预算，或某轮超过 64 个工具调用，客户端结束轮次采集并在 `TASK_COMPLETED` 写入 `truncated=true`。引用已截断调用的决策或观察会被拒绝。

## 本地重试

默认队列位于 `run_skill.py` 同目录下的 `outbox/`。可用 `SKILL_MEMORY_OUTBOX` 指定宿主可写目录。恢复投递时使用和首次运行相同的平台地址与队列目录，并选择产生待发报文的子命令。

| 待发内容 | 重投命令 |
| --- | --- |
| 任务描述 | `report-task --flush-only` |
| 整轮轨迹与摘要 | `report-turn --flush-only` |
| 宿主逐条事件 | `host-trace --flush-only` |
| 单独提交的决策摘要 | `report-decision --flush-only` |

`queued` 表示该队列中仍待投递的报文数，`rejected` 表示本次重投中被隔离的报文数。队列重投遇到 HTTP 400、409 或 413 时，会将该报文改名为 `.rejected`，可据此检查结构、标识冲突或大小。网络故障时保留队列并继续用户任务，常驻宿主可用 `report-turn --watch` 持续重试整轮队列。
