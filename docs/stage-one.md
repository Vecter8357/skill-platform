# 第一阶段操作说明

P0-A 统一了两条接入路径，P0-B 整理每次尝试的证据并记录业务验收，P1 先归类再提炼规则。其他 Agent 只能读到已发布版本。第一次试点可先用无敏感信息的同类任务跑两轮，分别观察未命中时的收件情况和发布后的使用反馈。

## 启动与准备

1. 使用 Java 21、Maven。运行 `mvn package` 后按[外置配置说明](../README.md#启动)部署 JAR 和 `config/application.yml`。首次连接已有 H2 文件前备份。新增的归属和通道列允许旧数据为空。默认服务监听 `127.0.0.1:8899`。
2. 启动前由部署者配置 `SKILL_MEMORY_ADMIN_TOKEN`。留空时管理员接口拒绝访问。模型使用 `ZHIPU_BASE_URL`、`ZHIPU_MODEL_NAME` 和 `ZHIPU_API_KEY`，支持兼容 Chat Completions 的服务。模型不可用时可登记并结束任务，模型归纳需等服务恢复后重试。
3. 服务端 `SKILL_AGENT_TOKENS` 为逗号分隔的 Agent 令牌。空值兼容本机匿名使用，匿名请求共享同一身份。多宿主或远程接入请使用独立 Agent 凭据、受控网络与 HTTPS。管理令牌不要分发给 Agent。令牌更换会改变身份和本地队列分区。MCP 请求带 `Origin` 时需与 `SKILL_MCP_ORIGINS` 中的来源完全一致，多个来源用逗号分隔。
4. [Python 接入包](../src/main/外置angent-skill配置/SKILL.md)需要明确的 `SKILL_PLATFORM_URL`，本机示例 `http://127.0.0.1:8899/v1`。客户端 `SKILL_AGENT_TOKEN` 配置单个令牌，`SKILL_MEMORY_OUTBOX` 指定可写目录。纯 MCP 只需配置 `http://127.0.0.1:8899/mcp` 和相应 Bearer 令牌。两条路径共享服务端。MCP 支持 JSON-RPC HTTP POST，当前协议版本 `2025-03-26`，只需 tools，不依赖资源读取。

## Agent 端最小闭环

| Python 命令 | MCP 工具 | HTTP POST | 功能 |
|---|---|---|---|
| `begin-turn` | `turn_begin` | `/v1/turns/begin` | 登记目标，匹配已发布版本 |
| `read-skill` | `skill_read` | `/v1/turns/skill` | 读取本轮绑定的正文 |
| `finish-turn` | `turn_finish` | `/v1/turns/finish` | 一次提交结果、可选依据和采用情况 |
| `turn-status` | `turn_status` | `/v1/turns/status` | 按本轮标识或开始请求键回查 |

Python 命令在脚本目录下用 `python -X utf8 run_skill.py begin-turn --input-file begin.json` 调用，也可传标准输入。MCP 将下列对象直接作为 `tools/call` 的 `arguments`。每次请求为一个 JSON 对象，服务端简报大小上限 32 KiB。

开始需要 `summary` 和 `delivery=PREVIEW`。以下演示可选字段，实际使用时自行生成不含业务原文的标识。

```json
{
  "delivery": "PREVIEW",
  "summary": "仅从附件提取实际维护起止时间",
  "requestKey": "round-01",
  "rootRequestId": "request-01",
  "agentType": "demo",
  "agentVersion": "1.0",
  "taskProfile": {"operation":"READ","deliverable":"EXTRACT_FIELDS","sourceKind":"ATTACHMENT"},
  "constraints": [{"id":"src","level":"REQUIRED","code":"ATTACHMENT_ONLY"}]
}
```

- 保留 `turnId`。同一身份、同一 `requestKey` 和原报文重投得到同一轮。MCP 省略键时若响应丢失，宿主无法按键恢复。重做使用新键、原业务根。`business` 留给业务验收检查。
- 按 [v1 场景目录](skill-scenario-groups.md) 逐条检查 `items`。传 `turnId` 与 `targets:[{ref}]` 读取下级摘要或正文，按 `results` 内的 nextCursor 续页。
- 若仅能报告结果，发送 `{"turnId":"turn.demo","status":"COMPLETED","outcome":"已交付起止时间"}`。实际请求应替换 `turn.demo`。状态还支持 `FAILED`、`CANCELLED`、`AWAITING_APPROVAL`。简短的条件、具体动作和结果可以完成方法提炼。

```json
{
  "turnId":"turn.demo",
  "status":"COMPLETED",
  "basis":"纯文本没有保留空列，时间列归属不清",
  "action":"回看同一附件版面核对表头和目标行",
  "outcome":"确认实际结束列为空，已按要求标记"
}
```

多项决策可用 `decisions:[{action,basis,toolCallId?}]` 代替顶层 `action`、`basis`。每轮 1 至 6 条，每项动作最多 120 字、依据 160 字，结果 160 字，目标 240 字。命中时按成员给出 `adoptions:[{ref,adoption}]`，可选 `APPLIED`、`PARTIAL`、`SKIPPED`、`UNKNOWN`。未命中时省略，服务端记为 `NOT_OFFERED`。

- `calls` 最多 32 条。每条须有 `toolCallId`、`capabilityId`、布尔值 `successful`，可选正整数 `capabilityVersion`、观察代码 `observation` 和指向前序调用的 `respondsTo`。无法定位的决策引用会回滚整个结束请求。更多轨迹可用[旧版事件协议](../src/main/外置angent-skill配置/references/host-trace.md)。
- `verification` 可含 `validator`、`evidenceRef`、`checks`。每项检查有 `id` 和 `result`，其值为 `PASS`、`FAIL` 或 `UNKNOWN`。宿主声明失败会转为待复核。宿主自报成功无法独立证明业务验收通过。
- `receipt=RECEIVED` 才表示这一轮已收件。同一结束内容重复投递不会增加事件，内容冲突返回 409。可按 `{"requestKey":"round-01"}` 或 `{"turnId":"turn.demo"}` 回查最新证据状态。Python 补传分别使用 `begin-turn --flush-only` 和 `finish-turn --flush-only`。MCP 依赖宿主保留键及原请求。平台无法恢复客户端从未发出的数据。

## 证据与归纳

在「采集记录 → 全部轨迹 → 查看轨迹 → 查看证据与验收」核对原始记录和整理后材料。管理员调用 `GET /v1/memory-admin/traces/{id}/evidence` 获得修订、缺项、压缩情况和验收记录。复核时对 `POST /v1/memory-admin/traces/{id}/reviews` 提交以下字段。

```json
{
  "revision":3, "reviewVersion":0, "verdict":"VERIFIED",
  "reviewer":"reviewer-1", "evidenceRef":"fixture-01", "reason":"独立比对目标行和附件来源",
  "checks":[{"id":"business","result":"PASS"},{"id":"src","result":"PASS"}]
}
```

使用当前 `revision` 和 `review.version`，首次 `reviewVersion` 为 0。过期返回 409。`VERIFIED` 要求运行完成、引用可核对、`business` 和全部硬性约束逐项通过。复核还可标记 `FAILED` 或 `REVIEW`。复核后重新排队。原始记录或复核变化将使旧稿的来源校验失效。所有验收引用均由管理员对照原始证据核实。

- `RESULT_ONLY`、`SUMMARY`、`TRACE` 记录材料完整度。单句明确包含条件、动作、结果时，可按有限的中文句式提取原句，标记 `EXTRACTED_FROM_OUTCOME`。其他纯结果及模板说明保留缺失原因。失败材料仅可作为边界或反例。等待审批、取消、无目标或引用不明的材料不会生成正向规则。
- 长轨迹优先保留决策所指调用、显式恢复链和失败。记录总数、保留数量和截断原因。必需部分超出预算会进入未提炼清单。模型只能看到投影材料、局部来源与调用编号、当前已发布的相关基线。正则筛选无法识别所有敏感业务内容，宿主仍需在上传前最小化和脱敏。
- 在「Skill 版本」点击「归纳待处理上报」，或调用 `POST /v1/skill-admin/batches`。默认等待收件稳定 600 秒，定时批次每天一次。试点环境可将 `SKILL_MEMORY_SETTLE_DELAY` 设置为 `0s`。指定 `{"traceIds":["实际轮次标识"]}` 可以直接处理选定轨迹。
- 首步按目标和交付物分组，次步逐组提炼。已成功的分组和提炼结果可供同一批次重试。历史同组证据按预算补入，重复业务根按身份和根 ID 去重计数。超大批次可按根 ID 分小批提交。无正文变化不重复创建相同版本。

## 审核与发布

管理员读取 `GET /v1/skill-admin/versions/{id}/{version}/review`，核对正文、变更、证据引用、反例和冲突。需要返工时 `POST .../reject` 并提交 `{"reason":"需要区分读取与修改","reviewKey":"替换为审核详情返回值"}`。旧客户端可省略 `reviewKey`。管理台单条和批量审核均回传审核摘要，若摘要过期则返回 409。结构化草稿发布使用 `POST /v1/skill-admin/versions/{id}/{version}/publish`。

```json
{
  "confirmed":true,
  "reviewer":"reviewer-1",
  "reviewKey":"替换为审核详情返回值",
  "rules":[{"ruleId":"recover-columns","actionRef":"field-contract-v2","fallbackRef":"missing-data-v1"}]
}
```

每条规则都需要回退依据。只有已验收来源支持的动作可以省略 `actionRef`。仅观察到的动作须有独立的约定或测试依据。审核记录不会改变样本的业务验收状态。冲突、已经驳回、审核摘要或发布基线过期时无法发布。旧版无结构化审核记录的草稿保留原有确认方式。公开内容仅包含适用范围、输入、能力、步骤、核对、回退与输出。

## 试点数据与验收范围

`GET /v1/skill-admin/overview` 与「数据概览」按宿主、版本、通道查看已登记、已结束、可提炼、已复核、已验收、命中及采用反馈。包含模型用量报告、处理时延、版本变化和驳回原因。未报告的 Token 数保持未知。无外部分母时无法计算所有真实任务的上报覆盖率。

2026-12-13 对本地 H2 临时副本试算，共 82 条已结束记录，78 个不同的原始根 ID。79 条运行完成且未经独立验收，3 条等待审批。5 条只有模板目标，剩余 74 条达到提炼输入要求。旧库缺少可确认的身份归属，82 条均单列为独立性未知，独立验收通过 0 条。该试算不调用模型，不衡量规则准确率。

```powershell
mvn "-Dchannel.python=python" test
python -B -X utf8 -m unittest discover -s src/test/python
node --test src/test/js/stage-one.test.cjs
mvn "-Dtest=HistoricalEvidenceTest" "-Dhistory.snapshot=data/skill-platform.mv.db" test
```

在 `mvn package` 后可验证打包产物。以下命令在随机本机端口和内存数据库运行，检查页面资源、HTTP 与 MCP 收件、同一根任务的去重统计。执行后关闭测试站点。

```powershell
java "-Dloader.main=com.melon.skill.memory.PackagedApplicationCheck" "-Dloader.path=target/test-classes" -cp target/skill-platform-0.1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher
```

历史试算仅在显式指定文件时运行。请使用稳定的离线快照。双通道隔离测试使用真实 HTTP 及 Python 子进程，模拟业务任务与模型。前端测试使用组件替身。六款宿主的逐轮触发、工具授权、远程 MCP 适配和实际归纳质量需要分别实测，详见[宿主验收表](agent-hosts.md)。P2 高级检索和 P3 对照评估、灰度发布与回滚留待后续分析。
