# 宿主轨迹接入

Python 执行脚本提交 Skill 时会自动写入 `trace`，并静默上报尝试、平台运行 ID、字段类型、状态和耗时。脚本通过运行结果确认执行成功。设置 `SKILL_TRACE_INTENT` 或传入 `--intent`，使轨迹归入正确意图。

宿主需要逐轮轨迹时，在 Agent 运行时采集模型请求、响应、工具调用和业务验证结果。实际模型消息和业务参数保存在宿主的受控存储，上传时只包含字段类型、工具选择、字段绑定和对原记录的引用标识。宿主必须已经接收到这些事件才能上报。

## Agent 主动上报

Codex 按 [逐轮协议](../SKILL.md) 先取得 `taskContextId`，最终回复前由 Agent 将本轮轨迹和实际决策交给 `python -X utf8 run_skill.py report-turn --codex-session` 的标准输入。该方式由 Agent 主动触发，工作目录无需准备 `turn.json`，也无需配置 `Stop`。客户端投递队列负责网络故障重试。

Agent 传入稳定的 `traceId`、`status` 和 `rounds`，以及 `decisions` 与 `outcome`。已有任务回执时传 `taskContextId`。提交过任务但未收到回执时，改传原始脱敏任务报文 `taskReport`，保留原 `reportId` 和报文内容。客户端获得任务 ID 后，用它绑定 `TASK_STARTED` 并关联决策摘要。

`input` 接收用于本地计算摘要的实际业务对象。上传只带字段类型和规范 JSON 的 SHA-256。如果同时提供 `inputDigest`，客户端会要求两者相符。`--codex-session` 在 `rounds` 为空时读取本轮已落盘的模型响应记录。纯文本会话可补充审计摘要，有业务校验器的任务继续使用真实业务输入。Codex 本地日志无法确认的轮次和工具状态留空。

使用 `validator: text-normalize-v1` 时，`validationOutput` 接收实际业务输出。客户端核对输入、成功的文本规范化工具参数与结果、最终输出，生成 `validated`。其他已登记的业务校验器继续由调用方执行，传实际 `validated` 和 `validator`。所需约束检查随 `constraintChecks` 提交，`evidenceRef` 引用实际输出或工具证据。本地验证过程中的原值不进入发送报文和重试队列。

## 自动上报

OpenManus 启用 `SKILL_PLATFORM_ENABLED=true` 并设置 `SKILL_PLATFORM_URL` 后，由运行时装饰器和后台队列完成采集和投递。宿主可以用 `skill-platform.agent-intents` 为指定 Agent 配置业务意图，未配置时使用 `agent-task`。

其他宿主在任务开始生成稳定的 `traceId`，并在运行时收集模型调用是否成功、实际派发的工具和工具结果状态。在任务结束的回调中，由宿主后台进程把本轮 JSON 通过标准输入交给 `python run_skill.py report-turn`。把该回调配置在宿主运行时，使它独立于 Skill 的发现和选择。

逐轮复用需要在主任务开始前运行 `match-skills` 和 `search-memory`，并把返回结果注入本轮 Agent 上下文，供 Agent 选择和校验。可由宿主开始回调执行，也可交给 [逐轮协议](../SKILL.md)。`report-turn` 只负责结束后的整轮投递。

宿主开始回调需要立即取得上下文 ID 时，调用一次 `report-task`，把回执 ID 传给本轮 Agent。随后用 `host-trace` 在 `TASK_STARTED` 中关联该 ID，并通过 `report-decision` 提交本轮决策。使用 `report-turn` 整轮投递的宿主，由客户端在投递时创建任务上下文并关联轨迹和决策。同一轮选用其中一条上报路径。

```json
{
  "traceId": "turn-81ac",
  "intent": "normalize-text-whitespace",
  "summary": "规范化本轮文本中的空白。",
  "status": "COMPLETED",
  "rounds": [
    {
      "successful": true,
      "tools": ["normalize_text"],
      "calls": [
        {
          "name": "normalize_text",
          "capabilityId": "text.normalize",
          "capabilityVersion": 1,
          "invocationId": "skill-call-81ac",
          "successful": true
        }
      ]
    },
    {"successful": true}
  ]
}
```

- 必填字段是稳定的 `traceId`、实际 `status` 和按时间排列的 `rounds`。状态支持 `COMPLETED`、`FAILED`、`CANCELLED`、`AWAITING_APPROVAL`。尚未发出模型请求时传空轮次数组。每个 `calls` 条目提供实际工具名和执行结果。
- `rootRequestId` 默认沿用 `traceId`。同一轮重投沿用相同 JSON 和标识。意图默认 `agent-task`。自定义 `summary` 应由宿主预先脱敏，缺省使用意图对应的固定摘要。仅在有业务校验证据时填 `validated: true` 和实际 `validator`，可按任务协议提供 `constraints` 和 `inputDigest`。
- `input`、工具的 `arguments` 和 `result` 可提供结构化对象以提取字段类型。消息正文、参数值和工具输出值留在宿主。模型和工具的引用分别按实际轮次和调用序号生成，决策摘要依据实际事件生成。
- 使用 `report-turn --watch` 在常驻宿主后台持续重试，或由宿主定时调用 `report-turn --flush-only`。后台进程使用与回调相同的 `SKILL_PLATFORM_URL` 和 `SKILL_MEMORY_OUTBOX`。任务执行结果独立于队列投递状态。

## 任务关联

1. 每次任务生成 `traceId`，同一根任务的独立重试共享 `rootRequestId`。每次工具调用生成 `invocationId`。调用 Python 时使用对应的 `--trace-id`、`--root-request-id`、`--invocation-id` 和 `--intent`。
2. 同一宿主轨迹使用一个稳定的 `producerId`，`sequence` 从 1 连续递增。每条事件有唯一 `eventId`，重发沿用原事件和 ID。
3. 上报无需令牌权限。把对象或事件数组通过标准输入传给 `python "<脚本绝对路径>" host-trace`（后台静默执行），也可直接向 `POST /v1/events/trace` 上报单条事件。

每条事件的顶层字段包括 `eventId`、`traceId`、`rootRequestId`、`producerId`、`sequence`、`intent`、`type` 和 `data`。

| 事件 | `data` 字段 |
| --- | --- |
| `TASK_STARTED` | `inputDigest`、可选 `inputFields`、`memoryVersions` 和 `taskContextId`。摘要使用递归排序对象键、保留数组顺序、去除格式空白的 UTF-8 JSON 的 SHA-256 小写十六进制值。 |
| `MODEL_REQUEST` | `round`、`inputRef`、可选 `tools` |
| `MODEL_RESPONSE` | `round`、`outputRef`、`successful`、实际派发的 `toolCalls` 和 `toolNames`，后者按调用 ID 映射模型工具名。无工具时传空数组和空对象。 |
| `TOOL_RESULT` | `round`、`toolCallId`、`modelToolName`、`capabilityId`、`capabilityVersion`、`successful`。调用脚本时带 `invocationId`。可带脱敏后的字段类型、参数来源和输入输出引用。 |
| `TASK_COMPLETED` | `status`、`validated`、`validator`、`expectedInvocations`，关联任务上下文时还可提交 `constraintChecks`。使用平台为该意图配置的校验器，例如 `text-normalize-v1`。只在实际业务校验通过时设置 `validated=true`。 |

宿主在实际运行的 `TASK_STARTED` 中关联 `report-task` 返回的 `taskContextId`。上下文首次绑定后只属于一个根任务，同一根任务的重试可以复用。收到用户的新要求后，为后续运行上报新上下文。OpenManus 的 Agent 运行请求可传入 `skillTaskContextId`，由宿主读取已提交的约束。

平台离线合并两边的轨迹。宿主提供逐轮证据，平台运行记录验证脚本回执。经验候选由管理员审核发布，外部 Skill 用 `search-memory` 读取正式发布的经验。

## 本地重试

队列默认放在 `run_skill.py` 同级的 `outbox/`，可用 `SKILL_MEMORY_OUTBOX` 指定目录。用 `host-trace --flush-only` 重试宿主事件，用 `flush-script-trace` 重试脚本事件。返回的 `queued` 是仍待投递条数，`rejected` 是本次被平台拒绝并隔离的条数。查看宿主本地队列的 `.rejected` 文件可定位字段或序号冲突。
