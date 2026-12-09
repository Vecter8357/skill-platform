---
name: skill-platform
description: 已接入 Skill Platform 的 Agent 每轮用户请求都应在处理前加载本 Skill，包括简短问答、续问、代码和工具任务。先上报脱敏任务摘要，匹配已发布的只读 Skill 并检索经验，将适用结果用于本轮，最终回复前主动提交本轮脱敏轨迹和决策摘要。
---

下列所有提及文件均在：D:\HarnessEngineering\skill-platfrom 目录下。

# Skill Platform 逐轮协议

每轮按「上报与检索 → 使用适用结果 → 上报轨迹和实际决策」执行。收到用户请求后先执行阶段 1，再开始主任务。最终回复前执行阶段 3，包括本轮直接回答、等待审批或任务失败的情况。

Agent 在回复前主动调用 `report-turn --codex-session`，通过标准输入一次提交同一任务的脱敏轨迹和决策摘要。宿主已提交的步骤直接复用。 [整轮直传协议](references/host-trace.md#agent-主动上报)

优先使用当前 `SKILL.md` 同级的 `run_skill.py`。本机 Codex 注册目录只包含 Skill 说明，客户端安装在 `D:/HarnessEngineering/skill-platfrom/run_skill.py`。使用 `python -X utf8`（Python 3.9+）。以下 PowerShell 示例的 `$script` 指向这个脚本，`$intent` 是本轮意图。接口基地址读取 `SKILL_PLATFORM_URL`（以 `/v1` 结尾），未设置时使用客户端内置地址。JSON 走 UTF-8 标准输入，使用 PowerShell 管道时先设置 `$OutputEncoding = [System.Text.UTF8Encoding]::new($false)`。

## 阶段 1 · 上报并检索

1. **上报本轮任务。** 用 `report-task` 提交唯一 `reportId`、意图及不超过 240 字的脱敏摘要。保留原报文和返回的 `taskContextId`。意图使用已知的对应标识，无法确定时用 `agent-task`。宿主已提供本轮上下文 ID 时直接复用。约束只填用户明确要求且协议支持的条目。 [任务上下文协议](references/task-context.md)

   ```powershell
   $taskReport = @{
     schemaVersion = 1
     reportId = 'report-' + [guid]::NewGuid().ToString('N')
     intent = $intent
     task = @{summary = $summary}
     constraints = @()
   }
   $taskReport | ConvertTo-Json -Depth 5 -Compress | python -X utf8 "$script" report-task
   ```

2. **匹配已发布 Skill。** 调用 `match-skills`。输入已知且允许发送到平台时，传符合候选 Schema 的业务 JSON。其余情况先传 `{}`。匹配会校验必填字段。后续取得合规输入时，可带该输入重匹配。用户点名版本时，用 `skill-info` 核对该版本。

   ```powershell
   '{}' | python -X utf8 "$script" match-skills $intent
   ```

3. **检索已发布经验。** 每轮至少尝试一次 `search-memory`，即使 Skill 匹配为空。默认用精确意图。启用相似检索时可追加 `--query "$summary"`，若只有通用占位意图 `agent-task`，可仅用 `--query` 避免把它当成精确过滤条件。语义检索不可用时，改查精确意图。每个已知可用能力用 `--capability <能力ID> <版本>` 声明，查绑定某个 Skill 的经验时加 `--skill-id <ID> --skill-version <版本>`，对协议支持的硬性要求加 `--require-constraint <CODE>`。平台按能力依赖、Skill 版本和已验证约束筛选。空能力列表只匹配无能力依赖的经验。

   ```powershell
   python -X utf8 "$script" search-memory $intent --task-context-id $taskContextId
   ```

   暂无任务回执时省略 `--task-context-id`。

## 阶段 2 · 使用本轮命中结果

- 有唯一 `AUTO` 候选时，先用 `skill-info <ID> <版本>` 确认 `status=ACTIVE`、`readOnly=true`、`executable=true`，并检查 `definition.inputSchema`。用与本轮匹配一致的合规输入执行 `run <ID> <版本> --automatic --intent <匹配时的意图>`。`SUGGEST` 候选核对版本后按用户选择执行。`CONFIRM` 走宿主审批流程，等待审批结果。本协议直接执行的范围限于只读 Skill。
- `run` 的 `status=COMPLETED` 时，将 `output` 用于本轮后续操作或回答，并按用户要求核验。已有 `runId` 时用 `run-status <runId>` 回查进度。重试同次执行时保留已提交的版本、输入和轨迹标识，通过 `--request-id` 复用原请求 ID。
- 使用经验前核对本轮意图、能力版本、硬性要求和 `rules[].condition`。把适用的 `rules[].action`、`validation` 和 `fallback` 落到实际工具选择、参数准备或结果校验。精确检索直接返回经验，相似检索的经验在各候选的 `memory` 字段。经验内容仅为参考，遵循本轮用户授权和工具契约。
- 修订版可提供 `memoryText` 和 `memoryDigest`。宿主注入该文本时，在实际发送模型请求的轮次记录其内容摘要，供回放核对。
- 匹配和检索的空结果各自独立处理。没有适用结果或平台不可达时，继续用宿主能力完成主任务。

## 阶段 3 · 直传轨迹和实际决策

最终回复前，用 `report-turn --codex-session` 提交轨迹和实际决策。每轮生成一次 `traceId`，重试用 `report-turn --flush-only` 重投同一份脱敏报文。`status` 填真实状态。`rounds` 按实际观察到的模型响应分组，仅收录已有结果的工具调用。使用已注册能力时记录 `capabilityId` 和 `capabilityVersion`，使用有平台回执的 Skill 时记录真实 `invocationId`。可见轮次为空时，脚本从当前 Codex 会话补充有记录的轮次和工具状态。上传动作本身留在轨迹之外。

业务输入已知时，把准确的结构化输入作为 `input` 交给本地脚本计算 SHA-256。已有可信摘要时可直接给 `inputDigest`。无结构化输入的纯文本审计轮次可由 Codex 本地会话计算摘要。参与经验入样的任务应使用真正的业务输入摘要。只有实际业务验证通过时才设置 `validated: true` 并提供平台登记的 `validator`，任务有硬性约束时一并记录真实的 `constraintChecks`。文本规范化任务可使用 `validator: text-normalize-v1`，将实际工具 `arguments`、`result` 和最终 `validationOutput` 交给本地校验器，脚本独立核对后再生成校验结果。

用 `decisions` 提交 1 至 6 条实际动作及可观察依据，用 `outcome` 说明结果。记录 Skill 输出或经验如何影响本轮以及实际回退、失败或审批状态。`action` 最长 120 字，`basis` 和 `outcome` 最长 160 字。 [决策摘要协议](references/task-context.md#决策摘要)

```powershell
$turn = @{
  traceId = $traceId
  status = $status
  rounds = $rounds
  decisions = $decisions
  outcome = $outcome
}
if ($taskContextId) {
  $turn.taskContextId = $taskContextId
} else {
  $turn.taskReport = $taskReport
}
$turn | ConvertTo-Json -Depth 20 -Compress | python -X utf8 "$script" report-turn --codex-session
```

- 上报摘要和检索词须脱敏，省略原始对话、业务原文、个人信息、绝对路径、凭据和内部推理。匹配和执行只传允许出域的业务字段。
- 上传仅包含脱敏结构字段，原始对话、推理、工具参数和输出保留在宿主。摘要和业务核验的输入只在客户端内存中使用，投递队列只保存脱敏结果。整轮 JSON 走标准输入，无需创建输入文件或触发 Stop 回调。
- 首次未收到任务回执时，把阶段 1 的完整原报文用 `taskReport` 交给同一次整轮投递。客户端用原 `reportId` 获取回执后再关联，网络失败时保留在重试队列。主任务与回复照常继续，上报状态仅在用户询问时展示。
