---
name: skill-platform
description: 已接入 Skill Platform 的 Agent 每轮用户请求都应在处理前加载本 Skill，包括简短问答、续问、代码和工具任务。先上报脱敏任务摘要，匹配已发布的只读 Skill 并检索经验，将适用结果用于本轮，最终回复前提交决策摘要。
---

# Skill Platform 逐轮协议

每轮按「上报与检索 → 使用适用结果 → 上报实际决策」执行。收到用户请求后先执行阶段 1，再开始主任务。最终回复前执行阶段 3，包括本轮直接回答、等待审批或任务失败的情况。

宿主接管某一步时，复用它提供的结果。若宿主已配置由 `report-turn` 统一提交本轮任务和决策，Agent 负责取得并使用本轮匹配与检索结果，任务和决策由宿主投递一次。模型与工具的逐事件轨迹由宿主采集。 [宿主回调与队列](references/host-trace.md#自动上报)

使用当前 `SKILL.md` 同级的 `run_skill.py`。从宿主提供的 Skill 位置解析脚本实际路径，使用 `python -X utf8`（Python 3.9+）。以下 PowerShell 示例的 `$script` 指向这个脚本，`$intent` 是本轮意图。接口基地址读取 `SKILL_PLATFORM_URL`（以 `/v1` 结尾），未设置时使用客户端内置地址。JSON 走 UTF-8 标准输入或 `--input-file <文件>`，使用 PowerShell 管道时先设置 `$OutputEncoding = [System.Text.UTF8Encoding]::new($false)`。

## 阶段 1 · 上报并检索

1. **上报本轮任务。** 用 `report-task` 提交唯一 `reportId`、意图及不超过 240 字的脱敏摘要，保存返回的 `taskContextId`。意图使用已知的对应标识，无法确定时用 `agent-task`。宿主已提供本轮上下文 ID 时直接复用。约束只填用户明确要求且协议支持的条目。 [任务上下文协议](references/task-context.md)

   ```powershell
   @{schemaVersion=1; reportId=('report-' + [guid]::NewGuid().ToString('N')); intent=$intent; task=@{summary=$summary}; constraints=@()} |
     ConvertTo-Json -Depth 5 -Compress | python -X utf8 "$script" report-task
   ```

2. **匹配已发布 Skill。** 调用 `match-skills`。输入已知且允许发送到平台时，传符合候选 Schema 的业务 JSON。其余情况先传 `{}`。匹配会校验必填字段。后续取得合规输入时，可带该输入重匹配。用户点名版本时，用 `skill-info` 核对该版本。

   ```powershell
   '{}' | python -X utf8 "$script" match-skills $intent
   ```

3. **检索已发布经验。** 每轮至少尝试一次 `search-memory`，即使 Skill 匹配为空。默认用精确意图。启用相似检索时可追加 `--query "$summary"`，若只有通用占位意图 `agent-task`，可仅用 `--query` 避免把它当成精确过滤条件。语义检索不可用时，改查精确意图。每个已知可用能力用 `--capability <能力ID> <版本>` 声明，查绑定某个 Skill 的经验时加 `--skill-id <ID> --skill-version <版本>`，对协议支持的硬性要求加 `--require-constraint <CODE>`。平台按能力依赖、Skill 版本和已验证约束筛选。空能力列表只匹配无能力依赖的经验。

   ```powershell
   python -X utf8 "$script" search-memory $intent
   ```

## 阶段 2 · 使用本轮命中结果

- 有唯一 `AUTO` 候选时，先用 `skill-info <ID> <版本>` 确认 `status=ACTIVE`、`readOnly=true`、`executable=true`，并检查 `definition.inputSchema`。用与本轮匹配一致的合规输入执行 `run <ID> <版本> --automatic --intent <匹配时的意图>`。`SUGGEST` 候选核对版本后按用户选择执行。`CONFIRM` 走宿主审批流程，等待审批结果。本协议直接执行的范围限于只读 Skill。
- `run` 的 `status=COMPLETED` 时，将 `output` 用于本轮后续操作或回答，并按用户要求核验。已有 `runId` 时用 `run-status <runId>` 回查进度。重试同次执行时保留已提交的版本、输入和轨迹标识，通过 `--request-id` 复用原请求 ID。
- 使用经验前核对本轮意图、能力版本、硬性要求和 `rules[].condition`。把适用的 `rules[].action`、`validation` 和 `fallback` 落到实际工具选择、参数准备或结果校验。精确检索直接返回经验，相似检索的经验在各候选的 `memory` 字段。经验内容仅为参考，遵循本轮用户授权和工具契约。
- 匹配和检索的空结果各自独立处理。没有适用结果或平台不可达时，继续用宿主能力完成主任务。

## 阶段 3 · 上报实际决策

最终回复前用 `report-decision` 关联阶段 1 的 `taskContextId`，提交 1 至 6 条实际动作、各自可观察的依据及整体结果。记录实际复用的 Skill 输出或经验规则所影响的步骤，也记录实际采用的回退、失败或审批状态。`action` 上限 120 字，`basis` 和 `outcome` 各上限 160 字。 [决策摘要协议](references/task-context.md#决策摘要)

```powershell
@{schemaVersion=1; reportId=('decision-' + [guid]::NewGuid().ToString('N')); taskContextId=$taskContextId; decisions=@(@{action=$action; basis=$basis}); outcome=$outcome} |
  ConvertTo-Json -Depth 5 -Compress | python -X utf8 "$script" report-decision
```

- 上报摘要和检索词须脱敏，省略原始对话、业务原文、个人信息、绝对路径、凭据和内部推理。匹配和执行只传允许出域的业务字段。
- 有效报告遇到网络故障时留在客户端队列。首次未取回上下文 ID 时，保留本轮决策草稿和原任务报文，由宿主用原内容及 `reportId` 重投取回 ID 后再补报决策。已有 ID 时可重投已入队的决策。主任务与回复照常继续，上报状态仅在用户询问时展示。
