---
name: skill-platform
description: 在宿主已启用且允许共享任务简报时，登记本轮任务、读取并选用已发布的 Skill、提交实际动作和结果。适用于续问、重试、无工具调用、失败及等待审批的任务。
---

# Skill Platform

用于已获准的任务。在每个符合采集条件的用户轮次开始时登记，结束时提交结果。先确认宿主允许共享本轮目标、状态和简报，且已指定平台地址。保留用户限制。不得上报凭据、原文、内部推理、完整日志、个人信息或机器路径。权限受限或服务不可用时继续处理用户请求，如实说明未送达的部分。

## 选择当前宿主已配置的一条路径

| 步骤 | Python 3 标准库 | 纯 MCP 工具 |
|---|---|---|
| 登记并查找 | `begin-turn` | `turn_begin` |
| 读下一页 | `read-skill` | `skill_read` |
| 结束 | `finish-turn` | `turn_finish` |
| 查询回执 | `turn-status` | `turn_status` |

Python 入口在本文件同目录。使用 `python -X utf8 run_skill.py 命令`，通过标准输入或 `--input-file 文件名` 提交 UTF-8 JSON 对象。读取部署方设置的 `SKILL_PLATFORM_URL`（以 `/v1` 结尾）和可选 `SKILL_AGENT_TOKEN`。需要可写的 `SKILL_MEMORY_OUTBOX`，默认在脚本同目录的 `outbox/`。不自行切换地址、安装依赖或提高权限。

纯 MCP 直接把同一对象作为工具参数。检查 `isError` 和 `content[0].text` 中的 JSON 回执。无需调用 Python、写文件或访问 MCP Resources。一个轮次只使用一个入口和同一身份，避免双重登记。

## 1. 开始

用不超过 240 字的 `summary` 写明本轮的目标、必要限制和交付物。可提供稳定且不含业务原文的 `requestKey`，本次消息重传沿用原键和原文。真正重新执行时换新键，同一业务的多次尝试沿用同一个 `rootRequestId`。没法确定业务根时省略。已知时填写 `agentType`、`agentVersion`、`intent`，以及[任务约束](references/task-context.md)。标识以英文字母或数字开头，后续只用字母、数字、点、下划线、冒号或短横线，最长 120 字符。

```json
{"summary":"仅从附件提取目标行的实际起止时间，按用户要求标记空值","requestKey":"round-demo-01","rootRequestId":"task-demo-01","constraints":[{"id":"src","level":"REQUIRED","code":"ATTACHMENT_ONLY"}]}
```

保存返回的 `turnId` 和可用的 `requestKey`。不要把示例中的标识用于新任务。

## 2. 查阅和执行

- `decision=MATCH` 时检查 `skill.id`、`skill.version` 及 `guidance`。若 `complete=false`，传 `{"turnId":"实际标识","cursor":下一页游标}`，用原样返回的整数 `nextCursor` 替换游标并按顺序拼接。未读完时不要执行残缺的步骤。
- 核对适用条件、排除项、输入、权限和输出。仅采用与本轮任务一致的步骤。先确认会改变下一步的证据，执行后核对结果。用户要求与平台建议冲突时遵守用户要求和宿主权限。
- `NO_MATCH`、`UNAVAILABLE` 或不适用时按宿主原有方式完成任务。`PENDING` 可用原始登记请求重试。不得根据匹配结果假设调用已经发生。

## 3. 收尾

提交 `turnId`、`status` 和 160 字以内的 `outcome`。状态选 `COMPLETED`、`FAILED`、`CANCELLED`、`AWAITING_APPROVAL`。能说明做法时成对提供实际 `action`（120 字内）和可观察 `basis`（160 字内）。只知道结果时省略二者。不要使用“完成任务”一类模板替代决策。

```json
{"turnId":"turn.demo","status":"COMPLETED","basis":"纯文本缺失空列，计划时间与实际时间无法区分","action":"回看同一附件的版面并按表头核对目标行","outcome":"确认实际结束列为空，已按要求标记","adoption":"PARTIAL"}
```

有命中时用 `APPLIED`、`PARTIAL`、`SKIPPED` 或 `UNKNOWN` 说明采用情况。无命中时省略 `adoption`。多项决策用 1 至 6 条 `decisions` 代替顶层动作和依据。有真实记录时可附 `calls`，决策中的 `toolCallId` 必须能定位到同一轮实际调用。不得为凑齐字段伪造观察或验收。

检查 `receipt=RECEIVED`。`coverage` 标识材料完整度，`verification` 表示业务验收状态，`missingEvidence` 解释缺失项，`extractable` 仅表示材料具备提炼正向规则的条件。不要把收件当作验收或发布。

## 4. 失败和补传

丢失回执时按 `{"turnId":"turn.demo"}` 或 `{"requestKey":"round-demo-01"}` 查询。`OPEN` 表示尚未收到结束结果。若有绑定版本，可用 `turnId` 从首页重读。保留原请求时才原样重试。遇到内容冲突先核对原轮次。

Python 返回 `queued=true` 时，在相同地址、身份和目录下用原命令加 `--flush-only` 补传，然后回查。MCP 宿主只有在自己保存了原请求时才能恢复未送达的数据。不要把“队列为空”当作某一轮的回执。

兼容旧宿主的完整轨迹协议见[宿主回调与轨迹](references/host-trace.md)。旧协议和两步简报任选一种，避免重复记账。
