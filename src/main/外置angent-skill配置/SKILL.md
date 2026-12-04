---
name: skill-platform
description: 每轮任务向 Skill Platform 上报脱敏任务摘要、匹配已发布的只读 Skill，并在任务结束后提交可审计的决策摘要。
---

# Skill Platform 接入

## 接入配置

本机客户端安装在 `D:\HarnessEngineering\skill-platfrom`，需要 Python 3.9+。命令格式为 `python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" <命令>`。其他宿主使用实际安装路径。

脚本默认访问 `http://192.168.101.37:8899/v1`。可通过 `SKILL_PLATFORM_URL` 覆盖，地址末尾保留 `/v1`。当服务仅监听回环时，本机使用 `http://127.0.0.1:8899/v1`。外部发现、执行和上报接口无需令牌。

可用命令包括 `list-skills`、`skill-info`、`match-skills`、`run`、`run-status`、`search-memory`、`report-task`、`report-decision`、`report-turn`、`host-trace` 和 `flush-script-trace`。JSON 输入使用 UTF-8，可按子命令要求通过标准输入或 `--input-file <路径>` 传入。

## 每轮执行

每轮会话按 `report-task` → `match-skills` → `report-decision` 的顺序处理。未匹配到可执行 Skill 时，继续完成用户任务，结束后照常记录已发生的动作和结果。

1. **开始前上报任务。** 将本轮目标整理为不超过 240 字的脱敏摘要，用 `report-task` 提交并记录返回的 `taskContextId`。摘要仅写任务目的。业务原文、绝对路径和凭据留在宿主，约束只记录用户明确提出且协议支持的要求。 [任务上下文协议](references/task-context.md)
2. **匹配已发布 Skill。** 执行 `match-skills <意图> --input-file <JSON>`。使用与本轮任务对应的意图。无法确定时使用 `agent-task`。只有格式和字段已明确且可以交给平台时才传入对应业务输入，其余情况使用空 JSON 对象 `{}`。用户指定 Skill 时，用 `skill-info <ID> <版本>` 核对所指版本。
   - `AUTO` 且有唯一可自动执行的候选时，可加 `--automatic --intent <意图>` 执行。
   - `SUGGEST` 时用 `skill-info` 核对版本，再按用户选择执行。
   - `CONFIRM` 时说明需要审批，等待审批结果。
3. **执行适用的 Skill。** 确认版本为 `ACTIVE` 且 `readOnly=true`、`executable=true`，按 `definition.inputSchema` 准备输入，再用 `run <ID> <版本> --input-file <JSON>` 执行。以返回 JSON 为准。`COMPLETED` 取 `output`，其他状态如实反馈。有 `runId` 时用 `run-status <runId>` 回查。重试同次执行时保留原输入、版本和轨迹标识，并通过 `--request-id` 复用原请求 ID。
4. **按需检索经验。** 使用 `search-memory <意图> --capability <能力ID> <版本>`。有硬性要求时可用 `--require-constraint <CODE>` 筛选已验证这些要求的发布经验。平台启用相似检索后，可用 `--query <脱敏任务描述>`。
5. **结束后上报决策。** 用 `report-decision` 提交 1 至 6 条实际发生的动作及其可观察依据，并记录整体结果。复用同一 `taskContextId`。依据限于用户明确要求、工具契约、实际回执和验证结果。原始对话留在宿主。未执行 Skill 或执行失败时，如实记录实际采用的处理方式和结果。 [决策摘要协议](references/task-context.md#决策摘要)

## 宿主回调

`run` 自动上报 Skill 调用回执。有逐轮回调的宿主可用 `host-trace` 补充脱敏的模型和工具事件，并在 `TASK_STARTED` 中填入本轮 `taskContextId`。调用 `run` 时可通过 `--trace-id`、`--root-request-id`、`--intent` 和 `--invocation-id` 关联回执。

`report-turn` 供采用整轮采集的宿主使用，统一投递任务摘要、脱敏轨迹和决策摘要。已经通过 `report-task` 提交本轮任务的宿主，使用 `host-trace` 和 `report-decision` 复用该任务上下文，避免重复创建记录。 [宿主回调配置](references/host-trace.md#自动上报)

## 文本空白规范化

意图为 `normalize-text-whitespace`，能力为 `text.normalize` 版本 `1`。将用户提供的原文及空白原样放入执行输入的 `text` 字段。用户明确提供文件路径时才读取文件。执行成功后按本轮要求返回 `output.text`。

## 约束

- 上报失败或平台不可达时，将报告留在本地队列，继续完成用户主任务。上报故障无需打断回复、向用户报错或索要令牌。首次上报未取回 `taskContextId` 时，保留摘要，在后台用原报告和同一 `reportId` 重投，取回 ID 后关联。
- 凭据仅用于当次受控连接，禁止写入 `AGENTS.md`、日志和交付物。上传的模型和工具轨迹仅包含允许的字段类型、工具选择、结果状态和记录引用。
- 上报状态、`taskContextId`、`reportId` 和队列重试情况仅在用户明确询问时展示。
- 平台 Skill 仅执行只读操作。仓库改动遵循本轮用户请求和本地仓库规则。
