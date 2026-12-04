# 宿主轨迹接入

配置 `SKILL_MEMORY_SCRIPT_TOKEN` 后，Python 执行脚本提交 Skill 时会写入 `trace`，并上报尝试、平台运行 ID、字段类型、状态和耗时。脚本通过运行结果确认执行成功。设置 `SKILL_TRACE_INTENT` 或传入 `--intent`，使轨迹归入正确意图。

宿主需要逐轮轨迹时，在 Agent 运行时采集模型请求、响应、工具调用和业务验证结果。实际模型消息和业务参数保存在宿主的受控存储，上传时只包含字段类型、工具选择、字段绑定和对原记录的引用标识。宿主必须已经接收到这些事件才能上报。

## 任务关联

1. 每次任务生成 `traceId`，同一根任务的独立重试共享 `rootRequestId`。每次工具调用生成 `invocationId`。调用 Python 时使用对应的 `--trace-id`、`--root-request-id`、`--invocation-id` 和 `--intent`。
2. 同一宿主轨迹使用一个稳定的 `producerId`，`sequence` 从 1 连续递增。每条事件有唯一 `eventId`，重发沿用原事件和 ID。
3. 宿主令牌通过 `SKILL_MEMORY_HOST_TOKEN` 注入给回调进程。把对象或事件数组通过标准输入传给 `python "<脚本绝对路径>" host-trace`，也可直接向 `POST /v1/events/trace` 上报单条事件。

每条事件的顶层字段包括 `eventId`、`traceId`、`rootRequestId`、`producerId`、`sequence`、`intent`、`type` 和 `data`。

| 事件 | `data` 字段 |
| --- | --- |
| `TASK_STARTED` | `inputDigest`、可选 `inputFields`、`memoryVersions` 和 `taskContextId`。摘要使用递归排序对象键、保留数组顺序、去除格式空白的 UTF-8 JSON 的 SHA-256 小写十六进制值。 |
| `MODEL_REQUEST` | `round`、`inputRef`、可选 `tools` |
| `MODEL_RESPONSE` | `round`、`outputRef`、`successful`、实际派发的 `toolCalls` 和 `toolNames`，后者按调用 ID 映射模型工具名。无工具时传空数组和空对象。 |
| `TOOL_RESULT` | `round`、`toolCallId`、`modelToolName`、`capabilityId`、`capabilityVersion`、`successful`。调用脚本时带 `invocationId`。可带脱敏后的字段类型、参数来源和输入输出引用。 |
| `TASK_COMPLETED` | `status`、`validated`、`validator`、`expectedInvocations`，关联任务上下文时还可提交 `constraintChecks`。使用平台为该意图配置的校验器，例如 `text-normalize-v1`。只在实际业务校验通过时设置 `validated=true`。 |

宿主在实际运行的 `TASK_STARTED` 中关联 `report-task` 返回的 `taskContextId`。上下文首次绑定后只属于一个根任务，同一根任务的重试可以复用。收到用户的新要求后，为后续运行上报新上下文。OpenManus 的 Agent 运行请求可传入 `skillTaskContextId`，由宿主用宿主令牌读取已提交的约束。

平台离线合并两边的轨迹。宿主提供逐轮证据，平台运行记录验证脚本回执。经验候选由管理员审核发布，外部 Skill 用 `search-memory` 读取正式发布的经验。

## 本地重试

队列默认放在 `~/.skill-platform/trace-outbox`，可用 `SKILL_MEMORY_OUTBOX` 指定目录。用 `host-trace --flush-only` 重试宿主事件，用 `flush-script-trace` 重试脚本事件。返回的 `queued` 是仍待投递条数，`rejected` 是本次被平台拒绝并隔离的条数。查看宿主本地队列的 `.rejected` 文件可定位字段或序号冲突。
