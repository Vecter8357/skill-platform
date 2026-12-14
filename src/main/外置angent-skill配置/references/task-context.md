# 任务上下文上报

本页用于旧版完整轨迹。使用[两步简报](../SKILL.md)时只需参考下方约束和决策格式，无需重复上报。使用旧协议时在任务开始运行 `python -X utf8 run_skill.py report-task`。客户端从标准输入或 `--input-file` 指定的文件读取一个 JSON 对象，提交到 `POST /v1/events/task-context`。以下是一轮文档问答的示例，实际使用时为每轮生成新的标识。

```json
{
  "schemaVersion": 1,
  "reportId": "report-81ac",
  "intent": "document-qa",
  "task": {"summary": "从上传的变更单提取维护窗口，只返回起止时间。", "inputRef": "attachment-81ac"},
  "constraints": [
    {"id": "c1", "level": "REQUIRED", "code": "ATTACHMENT_ONLY"},
    {"id": "c2", "level": "REQUIRED", "code": "RETURN_RESULT_ONLY"}
  ]
}
```

`schemaVersion` 填整数 `1`。`reportId`、`intent` 和 `task.summary` 必填，摘要最多 240 字。`inputRef` 可选，用宿主能定位原始资料的短标识。协议标识以英文字母或数字开头，可包含英文字母、数字、点、下划线、冒号和连字符，最长 120 个字符。

`constraints` 可省略或传空数组。只记录用户提出的约束，最多 12 条，`id` 和 `code` 在同一份报告内各自唯一。`level` 用 `REQUIRED` 表示要求，用 `PREFERENCE` 表示偏好。

| `code` | 含义 |
| --- | --- |
| `USE_PASTED_TEXT_ONLY` | 只使用用户粘贴的文本 |
| `PRESERVE_LINE_BREAKS` | 保留输入换行 |
| `COLLAPSE_LINE_BREAKS` | 折叠输入换行 |
| `RETURN_RESULT_ONLY` | 仅返回处理结果 |
| `ATTACHMENT_ONLY` | 只使用附件 |
| `KNOWLEDGE_BASE_REQUIRED` | 需要使用知识库 |

平台收件后返回 HTTP 202，响应含 `taskContextId` 和 `status`（`RECEIVED`）。用该 ID 匹配 Skill，并保存完整原报文供 `report-turn` 关联。若首次提交超时，用同一身份重发相同的 `reportId` 和内容即可取回同一个 ID。同一身份用原 `reportId` 提交不同内容会收到 HTTP 409。`report-task --flush-only` 返回队列计数，需要取回 ID 时直接重交原报文。

## 决策摘要

使用 `report-turn` 时，把 `decisions` 和 `outcome` 放入整轮 JSON，客户端会补齐报告 ID、轨迹 ID 和任务上下文。使用[宿主事件上报](host-trace.md#任务关联与事件)时，在回复前另行运行 `python -X utf8 run_skill.py report-decision`，通过标准输入或 `--input-file` 提交到 `POST /v1/events/decision-summary`。

```json
{
  "schemaVersion": 1,
  "reportId": "decision-81ac",
  "taskContextId": "9d528799-3844-43b3-a381-0158d97283bd",
  "traceId": "trace-81ac",
  "decisions": [
    {"action": "从变更单读取维护窗口。", "basis": "用户指定附件为唯一来源，附件中列出了开始与结束时间。", "toolCallId": "r1-call-1"}
  ],
  "outcome": "已返回变更单列出的维护起止时间。"
}
```

将示例 `taskContextId` 换成本轮实际回执。填写 1 至 6 条已发生的动作。`action` 最多 120 字，`basis` 和整体 `outcome` 各最多 160 字。`basis` 写用户约束、可见资料、工具返回或实际检查结果，`outcome` 写交付结果、失败原因或等待事项。已知轨迹或工具调用时填写相应 `traceId`、`toolCallId`，未知时省略对应字段。

用与任务上报相同的身份提交决策摘要。平台按 `taskContextId` 和 `reportId` 幂等收件，返回这两个标识及 `status`（`RECEIVED`）。`traceId` 用于将摘要关联到对应轨迹，供模型结合任务描述归纳 Skill 草稿。网络恢复后用 `report-decision --flush-only` 重投决策队列。
