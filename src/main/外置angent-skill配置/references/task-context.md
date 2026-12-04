# 任务上下文上报

启用 Skill Memory 后，宿主向 Python 客户端注入 `SKILL_MEMORY_SCRIPT_TOKEN` 和 `SKILL_PLATFORM_URL`。在执行本轮任务前，通过标准输入或 `--input-file` 将脱敏 JSON 交给 `run_skill.py report-task`。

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

重试复用相同的 `reportId` 和内容。用户变更要求时提交新报告。首次收到的 `taskContextId` 由宿主用于绑定本轮执行。网络异常后可重新提交原报告以取得 ID，或运行 `report-task --flush-only` 重投队列。

## 决策摘要

任务结束后，用同一脚本令牌把本轮决策摘要通过标准输入或 `--input-file` 传给 `run_skill.py report-decision`。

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
