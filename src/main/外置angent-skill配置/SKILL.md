---
name: skill-platform
description: 发现、匹配并调用 Skill Platform 已发布的只读 Skill，查询执行状态和已发布经验。适用于用户指定使用平台 Skill，或部署配置明确把任务交给平台的场景，包括文本空白规范化。
---

# Skill Platform

## 接入配置

宿主需要 Python 3.9+ 与命令执行权限。把本目录作为一个 Skill 安装到宿主，先按宿主机器修改下方的脚本绝对路径。

- 脚本路径在同目录下 `./run_skill.py`
- `SKILL_PLATFORM_URL` 由宿主设置为可达的 HTTP(S) 地址，末尾带 `/v1`。验证连通时请求 `/v1/skills`。
- Skill Memory 启用时，用 `SKILL_MEMORY_READER_TOKEN` 检索发布内容，用 `SKILL_MEMORY_SCRIPT_TOKEN` 执行并上报调用观测。只需检索时可省略脚本令牌。未启用 Skill Memory 的部署按服务要求设置 `SKILL_PLATFORM_TOKEN`。
- 宿主从环境变量注入令牌。对话输出、命令参数和输入 JSON 均不携带令牌。

以下命令中的 `<脚本绝对路径>` 取自上面的配置。执行或匹配需要输入时，从标准输入传入原始 UTF-8 JSON 对象，也可传 `--input-file <路径>`。PowerShell 通过文件传入非 ASCII 数据时可用 UTF-8 文件。

## 发现与执行

1. 用户已指定 Skill ID 和版本时，用 `skill-info <ID> <版本>` 核对 `status=ACTIVE`、`readOnly=true`、`executable=true`，再根据 `definition.inputSchema` 准备输入。
2. 用户仅提供任务时，用 `list-skills --intent <意图>` 查看可用版本，或以任务输入运行 `match-skills <意图>`。匹配返回 `AUTO`、`SUGGEST` 或 `CONFIRM`。仅当平台返回唯一可自动执行的目标时加上 `--automatic --intent <意图>`。对 `SUGGEST` 核对版本详情后按用户明确选择执行。遇到多个无法区分的候选，询问用户选择。遇到 `CONFIRM`，报告需要内部审批。
3. 调用 `python "<脚本绝对路径>" run <ID> <版本>`。以脚本 JSON 为准。`COMPLETED` 返回 `output` 和 `runId`。其他状态原样报告原因，有 `runId` 时可用 `run-status <runId>` 查询并沿用原执行令牌。超时或投递异常且需要重新提交同一次调用时，用 `--request-id` 填原请求 ID，保留原输入、版本及轨迹标识。没有选择到可执行的版本时，报告平台返回的状态。
4. 用 `search-memory <意图> --capability <能力ID> <版本>` 检索任务经验，可重复传 `--capability`。针对选定的 Skill 再传 `--skill-id <ID> --skill-version <版本>`。经验用于辅助选择与核验。需要影响首次工具选择时，由宿主在首次规划前执行任务级检索。
5. 平台启用向量检索后，可用 `search-memory --query "<简短任务描述>" --capability <能力ID> <版本>` 检索相似的发布经验。通过位置参数传入意图可缩小范围。结果中的 `memory` 是正式经验，`matchType` 区分相似召回与精确回退。描述只包含任务目的，原始业务数据和凭据留在宿主。

本轮有硬性要求时，精确或相似检索都应为每个已支持的条件传入 `--require-constraint <CODE>`。检索返回的 `verifiedConstraints` 表示经验已经验证过的约束，执行仍以本轮用户要求为准。

## 文本空白规范化

意图使用 `normalize-text-whitespace`，能力为 `text.normalize` 版本 `1`。从当前对话提取用户给出的原文，保留所有空白。用户明确给出文件路径时才读取文件。将原文放入 JSON 的 `text` 字段，从当前平台找到实际发布的 Skill ID 和版本。该任务可使用平台内置能力独立执行。

成功时，直接使用脚本返回的 `output.text` 和 `runId`。例如传入 `{"text":"  hello    skill platform  "}` 后，回复采用以下格式。

```text
规范化结果：hello skill platform
平台运行 ID：<实际 runId>
```

## 轨迹上报

设置脚本令牌后，执行脚本会记录调用和平台运行回执。需要接入逐轮模型与工具回调，或重试本地待投递事件时，按 [宿主轨迹接入](references/host-trace.md) 配置。

宿主开启任务上报时，执行前将本轮目标写成简短脱敏摘要，按 [任务上下文协议](references/task-context.md) 整理用户明确给出的要求，通过标准输入调用 `run_skill.py report-task`。将返回的 `taskContextId` 交给宿主，供实际执行轨迹关联。

启用任务上报后，每次任务结束都要根据本轮实际发生的操作整理 1 至 6 条可审计的决策摘要，写明采取的动作、可观察的依据和最终结果，调用 `run_skill.py report-decision`。复用本轮的 `taskContextId`，有已知的宿主轨迹和工具调用标识时附上引用。摘要使用简短事实，原文、凭据和不可见的内部推理留在上报范围之外。 [决策摘要协议](references/task-context.md#决策摘要)
