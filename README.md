# Skill Platform

**简体中文** | [English](./README.en.md)

***本项目奔着蒸馏模型加蒸馏人类的方向去的（笑话），实际只是为了如何让智障模型稍微聪明点的方向***
- Skill Platform 从通过业务校验的成功任务中自动学习经验，离线归纳模型如何选择工具、传入参数、安排执行顺序和验证结果。经验经回放验证与人工审核后发布，外部 Agent 可按任务检索并复用。平台也支持发布、匹配和执行可复用的 Skill。
通过给外部任意Agent增加指定skill和Python脚本，即可远程总结学习归纳方法论
```mermaid
flowchart TD
    A["采集通过业务校验的成功任务轨迹"] --> B["离线核验轨迹并归纳经验"]
    B --> C["生成经验候选"]
    C --> D{"留出用例回放验证"}
    D -->|通过| E{"管理员审核"}
    D -->|失败| F["保留候选，等待重新评估"]
    E -->|批准| G["发布 Skill Memory"]
    E -->|退回| F
    G --> H["外部 Agent 按任务检索并复用经验"]
```

## 代码结构

| 源码位置 | 职责 |
| --- | --- |
| `com.melon.skill.SkillApplication` | Spring Boot 入口、配置扫描和调度启动 |
| `com.melon.skill.workflow` | Skill API、DAG 校验、完成事件学习、版本库、匹配、执行、能力连接和签名包 |
| `com.melon.skill.memory` | 轨迹接入与关联、样本核验、模型归集、留出回放、审核发布和经验检索 |
| `com.melon.skill.access` | Skill Memory 角色校验、外部 API 访问范围和运行归属 |
| `com.melon.skill.config` | 平台、批处理和模型配置绑定 |
| `com.melon.skill.storage`、`support` | H2 记录与事务、共用校验及摘要 |
| `src/main/resources/static` | 管理台 |
| `src/main/外置angent-skill配置` | 部署给外部 Agent 的 Skill 说明、Python 客户端和宿主回调协议 |
| `src/test` | Java 回归与外部 Python 调用的端到端验证 |

## 启动

需要 Java 21 和 Maven。默认使用文件型 H2，数据库和导出签名密钥保存在项目的 `data/` 下。

```powershell
mvn clean package
java -jar target/skill-platform-0.1.0-SNAPSHOT.jar
```

打开 [管理台](http://127.0.0.1:8096/)。API 前缀为 `/v1`，可用 `GET /v1/skills` 验证连通性。`GET /v1` 本身没有路由。局域网部署通过 `SKILL_BIND_ADDRESS` 指定服务端网卡地址，用 `SKILL_PORT` 配置端口。客户端使用能访问该网卡的地址。

Skill Memory 默认关闭。关闭时访问范围由监听地址和网络环境控制。开启后 API 按角色令牌鉴权，外部令牌可提交已发布的只读 Skill，运行结果按提交令牌隔离。内部轨迹和审核接口使用管理员令牌。此服务的部署单位是单实例、单数据池。

| 配置 | 用途 |
| --- | --- |
| `SKILL_BIND_ADDRESS`、`SKILL_PORT` | 默认 `127.0.0.1` 和 `8096` |
| `SKILL_DB_URL` | H2 JDBC 地址，集成测试使用独立内存库 |
| `OPENMANUS_SKILL_CONNECTOR` | OpenManus Connector，默认 `http://127.0.0.1:8898/api/skill-connector`。内置 `text.normalize` 和 `text.length` 可独立执行 |
| `skill-platform.connectors.<前缀>` | 为其他接入方配置固定 Connector URL，例如 `docs` 路由 `docs.read` |
| `SKILL_EMBEDDING_URL`、`SKILL_EMBEDDING_MODEL`、`GJLD_EMBEDDING` | 可选语义嵌入。填写实际嵌入接口 URL，网络请求只携带已规范化的意图标识。嵌入不可用时，精确意图仍可自动触发，近似文本仅用于建议 |
| `skill-platform.trusted-keys.[<keyId>]` | 跨实例导入时信任的发布者公钥，来自源实例 `GET /v1/signing-key` |

## 学习与调用

接入方向 `POST /v1/events/run-completed` 发送结构化完成事件。应使用稳定的 `eventId` 和全局唯一的 `rootRequestId`，在投递重试时沿用原 ID。重复运行按规范化的结构指纹累计，第三次独立成功创建一个候选。显式记录使用 `POST /v1/skills/drafts`，传入 `eventId`。完成事件尚未到达时会返回 `202` 并登记，成功后填充草稿。

```json
{
  "eventId": "example:run-1",
  "rootRequestId": "example:request-1",
  "origin": "DAG",
  "status": "COMPLETED",
  "finishReason": "END_REACHED",
  "outputValidated": true,
  "intent": "normalize-text-whitespace",
  "allowedCapabilities": ["text.normalize"],
  "inputSchema": {"type":"object","properties":{"text":{"type":"string"}},"required":["text"]},
  "outputSchema": {"type":"object","properties":{"text":{"type":"string"}},"required":["text"]},
  "workflow": {
    "nodes":[{"id":"normalize","kind":"CAPABILITY","target":"text.normalize","version":1,"effect":"READ_ONLY","after":[],"bindings":{"text":"input.text"}}],
    "output":{"text":"nodes.normalize.text"}
  },
  "receipts":[{"nodeId":"normalize","successful":true}]
}
```

Agent 成功事件的 `finishReason` 为 `FINAL_ANSWER`。`text.normalize` 与 `text.length` 可直接本地执行。事件携带字段结构和参数映射，实际输入、密钥、认证头、网页内容及文件路径都应留在来源运行环境。首版支持对象 Schema 与基础字段类型，支持 `input.<字段>`、`nodes.<节点>.<字段>` 和布尔条件引用。调用外部 Connector 前会复核能力版本和风险。

| 用途 | API |
| --- | --- |
| 版本列表与详情 | `GET /v1/skills`、`GET /v1/skills/{id}/versions/{version}` |
| 发布、停用、创建新版本 | 对版本调用 `POST /publish`、`POST /disable`、`POST /revise` |
| 自动触发设置 | 对版本调用 `PUT /automatic`，请求体为 `{"enabled":true}` |
| 匹配 | `POST /v1/skills/match`，请求体为 `intent` 与 `input` |
| 执行与结果 | `POST /v1/skill-runs`，传入 `id`、`version`、`requestId`、`input`。自动执行同时传入 `automatic:true` 和 `intent`。轮询 `GET /v1/skill-runs/{id}` |
| 执行审批 | `POST /v1/skill-runs/{id}/approvals`，传入待审批项的 `digest` 与 `confirmed` |
| 能力停用 | `PUT /v1/capabilities/{id}/state`，请求体为 `{"enabled":false}` |

Connector 实现 `GET /capabilities/{id}` 返回 `id`、`version`、`effect`、`enabled`、`inputSchema` 和 `outputSchema`。执行接口为 `POST /capabilities/{id}/invoke`，接收 `version`、`effect`、`input`、`idempotencyKey` 和 `approved`，返回声明的输出对象。带副作用的 Connector 应对同一幂等键去重，并保留外部操作的查询凭据。

DAG 运行固定使用已发布的版本，限制嵌套三层，并复核当前链和实时依赖状态。副作用节点暂停等待审批，审批固定到本次节点和实际参数。重启后继续接收排队和待审批的运行。对于重启时状态仍为执行中的运行，记录为待人工核对的失败，避免重新派发未知结果的操作。

## 外部 Agent 接入

把 [外部 Skill 目录](src/main/外置angent-skill配置/) 整体放入宿主可读取的 Skill 路径。根据该机器的位置修改 `SKILL.md` 中的脚本绝对路径，并在宿主配置 `SKILL_PLATFORM_URL` 和对应的角色令牌。客户端使用 Python 3.9+ 标准库。

以下示例适用于平台上已发布一个 `normalize-text-whitespace` Skill 的情况。

```powershell
$script = (Resolve-Path -LiteralPath 'src/main/外置angent-skill配置/run_skill.py').Path
$env:SKILL_PLATFORM_URL = 'http://127.0.0.1:8096/v1'
$versions = @(python $script list-skills --intent normalize-text-whitespace | ConvertFrom-Json)
if ($versions.Count -ne 1) { throw '请先确认要执行的已发布版本' }
$skill = $versions[0].definition
'{"text":"  hello    skill platform  "}' | python $script run $skill.id $skill.version
```

`skill-info` 显示版本契约，`match-skills` 根据业务输入返回候选，`run-status` 用原执行令牌查询运行。平台匹配为 `AUTO` 时，可给 `run` 添加 `--automatic --intent <意图>`。执行超时后，使用已有 `runId` 查询，或保留原请求 ID 和参数重试。输出结果包含实际 `status`、`runId` 和 `output`。

启用 Skill Memory 后，按任务上下文协议准备 `task-context.json`，用脚本令牌上报本轮脱敏任务描述和用户约束。将返回的 `taskContextId` 交给宿主，宿主在 `TASK_STARTED` 中绑定本轮实际轨迹，并通过 `host-trace` 或轨迹 API 上报。 [任务上下文协议](src/main/外置angent-skill配置/references/task-context.md) · [宿主轨迹接入](src/main/外置angent-skill配置/references/host-trace.md)

```powershell
python $script report-task --input-file ./task-context.json
python $script search-memory normalize-text-whitespace --capability text.normalize 1 --require-constraint COLLAPSE_LINE_BREAKS
```

检索时为每项硬性要求传入 `--require-constraint <CODE>`。平台只返回已验证这些约束且来源仍有效的正式经验。启用 Qdrant 后，可追加 `--query '将文本换行和重复空格折叠成单个空格'` 按任务描述检索。

任务结束后，外部 Agent 用 `report-decision` 上报本轮实际动作、可观察的依据和结果。摘要关联任务上下文与宿主轨迹，供管理员审核时查阅。 [决策摘要协议](src/main/外置angent-skill配置/references/task-context.md#决策摘要)

## ZIP 迁移

管理页可下载已发布版本的 `skill.zip`，对应 `GET /v1/skills/{id}/versions/{version}/export`。包内包含 `SKILL.md`、完整 DAG、输入输出 Schema、触发定义、策略、锁定的能力依赖、所需子 Skill 定义与 Ed25519 签名。运行快照、实际凭据和历史数据留在源实例。

将源实例公钥加入目标实例的受信配置后，用管理页导入，或向 `POST /v1/skill-imports` 上传 multipart 的 `file`。导入的新版本为草稿，先发布所需子 Skill，再发布根 Skill。目标实例按自己的连接器绑定逻辑能力，并重做执行状态和自动触发设置。

## Skill Memory

处理顺序为轨迹收件、离线验证与归集、留出回放、审核发布和检索。平台分别存储待处理轨迹、候选和正式版本。外部检索只读取正式发布且证据有效的版本。

启用时设置 `SKILL_MEMORY_ENABLED=true`，按职责分别提供 `SKILL_MEMORY_HOST_TOKEN`、`SKILL_MEMORY_SCRIPT_TOKEN`、`SKILL_MEMORY_READER_TOKEN` 和 `SKILL_MEMORY_ADMIN_TOKEN`。模型连接、证据撤回和回放 API 见 [Skill Memory 部署与联调](docs/skill-memory-operations.md)。

设置 `SKILL_MEMORY_VECTOR_STORE_PROVIDER=qdrant` 可复用现有 Qdrant 实例，并为已发布经验启用独立索引。外部 Agent 可通过 `search-memory --query` 按任务描述检索，相似结果仍由 H2 核验发布状态、来源证据和能力版本。 [相似检索配置](docs/skill-memory-operations.md#按任务描述检索)

## 回归验证

```powershell
mvn package
python src/test/python/skill_memory_e2e.py target/skill-platform-0.1.0-SNAPSHOT.jar
```

Python 联调会启动临时实例，验证版本发现、自动匹配与执行、运行查询、轨迹上报、离线归集、回放审核、经验检索与撤回。加 `--task-context` 验证任务上报与冲突约束过滤，加 `--qdrant` 验证向量召回。可用 `--live-model` 改用已配置的真实模型，或用 `--host <本机局域网IPv4>` 从局域网网卡地址调用。

## LangChain4j-Springboot 联调

先构建此项目，再到 LangChain4j-Springboot 根目录执行：

```powershell
mvn -pl openmanus-app -am '-Dtest=SkillPlatformEndToEndTest,SkillTaskValidatorsTest,DefaultAgentRuntimeTest,DagWorkflowServiceTest,SharedReActRegressionTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dskill.platform.jar=D:/Code/Java/skill-platform/target/skill-platform-0.1.0-SNAPSHOT.jar' test
```

测试启动一个独立 Skill Platform 进程，通过 HTTP 走实际 Agent Runtime、原有 DAG 引擎、完成事件队列及 Connector。模型决策使用可重复的测试替身，DAG 运行仓库使用测试替身。测试也验证平台发布的只读版本可以作为 OpenManus 的 `SKILL` Capability 调用。

## 免责声明与非商用声明

本项目由项目维护者独立维护，GitHub 提供代码托管服务。项目按现状提供。在适用法律允许的范围内，维护者对软件的功能、准确性、可用性和适用性不作保证，亦不承担因使用、部署或无法使用本项目而产生的损失。

本项目仅供个人学习、研究和非商业评估，**禁止用于任何商业用途**，包括商业部署、收费服务、转售及集成到商业产品或服务中。

公开仓库的浏览和 Fork 适用 GitHub 平台条款。 [GitHub 仓库许可说明](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/licensing-a-repository)
