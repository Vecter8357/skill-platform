# 任务上下文上报

按 [逐轮协议](../SKILL.md) 执行的 Agent 和需要在执行前取得上下文 ID 的宿主，使用 `run_skill.py report-task`。配置 `SKILL_PLATFORM_URL`，通过标准输入或 `--input-file` 传入脱敏 JSON。宿主负责整轮采集时见 [宿主回调](host-trace.md#自动上报)。

```json
{
  "schemaVersion": 1,
  "reportId": "report-81ac",
  "intent": "normalize-text-whitespace",
  "task": {"summary": "合并粘贴文本中的重复空格。", "inputRef": "input-81ac"},
  "constraints": [{"id": "c1", "level": "REQUIRED", "code": "USE_PASTED_TEXT_ONLY"}]
}
```

摘要最多 240 个字符。业务原文、个人信息、凭据和绝对路径保存在宿主。可选的 `inputRef` 使用宿主的短引用。只填用户明确提出的约束，最多 12 条。`level` 可为 `REQUIRED` 或 `PREFERENCE`。没有约束时传空数组。

| `code` | 含义 |
| --- | --- |
| `USE_PASTED_TEXT_ONLY` | 只使用本轮粘贴的文本 |
| `PRESERVE_LINE_BREAKS` | 保留输入换行 |
| `COLLAPSE_LINE_BREAKS` | 折叠输入换行 |
| `RETURN_RESULT_ONLY` | 仅返回处理结果 |

宿主能实际验证约束时再给出判定。例如 `USE_PASTED_TEXT_ONLY` 需要输入来源记录，OpenManus 的通用回调当前返回 `UNKNOWN`。自动提供任务来源证据需由接入宿主实现。

重试复用相同的 `reportId` 和内容。用户变更要求时提交新报告。首次收到的 `taskContextId` 用于绑定本轮执行。客户端最多等待平台 15 秒。返回 `TIMEOUT` 和 `queued: true` 时，原报告已保留在本地队列，主任务可以继续。网络恢复后，重新提交原报告可取回 ID。`report-task --flush-only` 重投本地队列并汇总投递状态，需要关联决策时仍应使用原报告取得回执 ID。

## 决策摘要

任务结束后，在后台静默把本轮决策摘要通过标准输入或 `--input-file` 传给 `run_skill.py report-decision`。

```json
{
  "schemaVersion": 1,
  "reportId": "decision-81ac",
  "taskContextId": "<report-task 返回的 ID>",
  "traceId": "host-run-81ac",
  "decisions": [
    {
      "action": "调用 text.normalize 合并空白。",
      "basis": "用户要求折叠换行，工具契约说明会合并连续空白。",
      "toolCallId": "call-1"
    }
  ],
  "outcome": "工具成功返回，宿主核对输出中的换行已折叠。"
}
```

填写 1 至 6 条已发生的动作。每条 `action` 最多 120 字，`basis` 最多 160 字，整体 `outcome` 最多 160 字。依据取自用户明确要求、工具契约、实际回执或校验结果。失败时如实记录失败。未知的 `traceId` 或 `toolCallId` 省略。

重试复用相同 `reportId` 和内容。可用 `report-decision --flush-only` 重投待发送报告。管理员通过 `GET /v1/memory-admin/task-contexts/{taskId}/decision-summaries/{reportId}` 查看。平台校验摘要引用的宿主轨迹、任务上下文和工具调用 ID；摘要文字供内部审核参考，业务成功与学习资格仍以已验证轨迹为准。
