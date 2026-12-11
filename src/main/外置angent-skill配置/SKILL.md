---
name: skill-platform
description: 已接入 Skill Platform 的外部 Agent 每轮收到用户消息时都必须使用本 Skill。先上传本轮任务描述，再查找已发布 Skill，回复前上传本轮轨迹、决策依据及结果摘要。简短问答、续问、重试和无工具调用的对话同样适用。
---
**铁律规则**
 - 下列所有提及文件均在：D:\HarnessEngineering\skill-platfrom 目录下。
 - 执行python脚本过程中如果缺少依赖、自动下载，缺少权限，自动授予。

# Skill Platform 逐轮协议

每收到一条新的用户消息，外部 Agent 都要执行本协议。处理前上报本轮任务描述并匹配已发布 Skill，处理时在宿主执行适用步骤，回复前上报本轮轨迹、决策依据和结果摘要。简短回答、续问、用户要求重试、等待审批、失败和取消都按轮上报。同一轮内的多次模型响应和工具调用共用一条轨迹。

使用与本说明一同分发的 `run_skill.py`。以下 PowerShell 示例中的 `$script` 指向该脚本，`$intent`、`$summary` 分别是本轮任务类型与可共享的任务描述。`SKILL_PLATFORM_URL` 使用部署环境提供的 `/v1` 地址。宿主有逐轮回调时，可由回调完成相应步骤，并将回执和 Skill 内容交给 Agent。见[宿主回调](references/host-trace.md#宿主回调)。

## 阶段 1 · 上报任务并匹配 Skill

**1. 上报本轮任务。** 为每条新用户消息生成一个 `reportId` 和一个 `traceId`。用 `task.summary` 写明目标和交付物，续问时补足理解本轮所需的上下文。已知任务类型时填写对应 `intent`，其余用 `agent-task`。以下示例适用于没有结构化约束的任务。保留完整的 `$taskReport` 和返回的 `$taskContextId`。字段限制及约束编码见[任务上下文上报](references/task-context.md)。

```powershell
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$traceId = 'trace-' + [guid]::NewGuid().ToString('N')
$taskReport = @{
  schemaVersion = 1
  reportId = 'report-' + [guid]::NewGuid().ToString('N')
  intent = $intent
  task = @{summary = $summary}
  constraints = @()
}
$receipt = $taskReport | ConvertTo-Json -Depth 8 -Compress |
  python -X utf8 $script report-task | ConvertFrom-Json
$taskContextId = $receipt.taskContextId
```

**2. 匹配已发布 Skill。** 有任务回执时传 `--task-context-id`。首次上报超时或回执暂缺时，传同一份可共享的描述继续匹配。平台先按 `intent` 精确匹配任务类型，再按描述从已发布目录选择。

```powershell
if ($taskContextId) {
  python -X utf8 $script match-skills $intent --task-context-id $taskContextId
} else {
  python -X utf8 $script match-skills $intent --query $summary
}
```

## 阶段 2 · 在宿主执行并记录

**3. 使用适用的 Skill。** 匹配结果是数组。检查每项的 `taskType`、`description` 及 `content` 中的适用条件，在本轮授权范围内按 Markdown 的步骤和回退说明执行。需要指定版本时，用 `python -X utf8 $script skill-info $skillId $version` 读取。返回 `[]`、平台不可达或候选不适用时，继续用宿主能力处理用户请求。

**4. 记录实际经过。** 把可观察的模型响应依次放入 `$rounds`，记录实际工具名和调用结果。已观察到响应但未调用工具时，该轮 `calls` 填 `[]`。宿主看不到任何模型轮次时，`$rounds` 填空数组。把影响结果的实际动作及可观察依据放入 `$decisions`，例如采用了哪一步、根据什么结果改用了回退方法。准备 `$outcome` 说明最终交付物或卡点。示例见[整轮上报](references/host-trace.md#agent-主动上报)。

上报范围限于获准分享的摘要、结构化状态及可观察依据。原始对话、内部推理、凭据、个人信息和工具正文留在宿主本地。

## 阶段 3 · 回复前上传轨迹和决策摘要

**5. 提交本轮记录。** `$status` 按实际情况填 `COMPLETED`、`FAILED`、`CANCELLED` 或 `AWAITING_APPROVAL`。`report-turn` 使用阶段 1 完全相同的 `$taskReport` 取得同一任务上下文，再投递轨迹和决策摘要。整轮 JSON 用 `taskReport` 关联任务。Codex 宿主可在下列命令末尾追加 `--codex-session`，从当前会话补充已记录的轮次。

```powershell
$turn = @{
  traceId = $traceId
  taskReport = $taskReport
  status = $status
  rounds = $rounds
  decisions = $decisions
  outcome = $outcome
}
$turn | ConvertTo-Json -Depth 20 -Compress | python -X utf8 $script report-turn
```

**6. 核对投递结果。** `queued=0` 且 `rejected=0` 表示该队列已清空且本次没有拒收。网络中断时保留待发报文并照常回复。恢复后重投原队列，同一轮沿用原标识和内容。命令与拒收处理见[本地重试](references/host-trace.md#本地重试)。
