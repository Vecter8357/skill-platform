# 管理台 Git 导入与 Skill 使用场景

> **方案更新**　[真实 Git 导入验证与新版阶段计划](git-import-check/README.md)采用平台返回场景摘要、Agent 本地判断的方式。下文及配套原型保留为早期平台判定方案，供对照使用。

**实现方案 · 待开发**　管理员粘贴 Git 仓库链接，选择一个或多个 Skill，逐个填写使用场景，试算后发布。Agent 先看符合条件的场景摘要，决定采用时才读正文。Git 导入、平台归纳和已有 Skill 使用同一套场景规则。

[打开页面原型](skill-git-prototype.html) · [从 Git 导入](skill-git-prototype.html#git) · [Agent 试算](skill-git-prototype.html#test) · [整体流程](skill-git-prototype.html#flow) · [置信度与验证计划](skill-git-prototype.html#score)

原型使用内置示例，直接用浏览器打开即可。所有更改只在当前页面有效，刷新后重置。可在编辑页将项目名改成 `billing`，再依次选择「明确点名」、关闭「明确点名时允许跨项目」，观察结果变化。点击「试算已发布版本」可对照线上规则，返回后保留本次编辑。选择「从 Git 导入」可演练批量选择、配置、审核和驳回。

## 整体流程

```mermaid
flowchart TB
    subgraph admin["管理台"]
        A["Git 链接、分支、目录"] --> B["固定提交并扫描 SKILL.md"]
        B --> C["选择 Skill，逐项编写场景"]
        U["上游更新，继承已审规则"] --> B
        M["已有 Skill 或归纳稿"] --> C
        C --> D["试算并保存草稿"]
        D --> E{"来源、依赖和规则审核通过？"}
        E -- 否 --> F["暂缓发布或驳回，原发布版继续生效"]
        E -- 是 --> G["发布正文和策略快照"]
    end
    subgraph runtime["本轮请求"]
        H["宿主提供项目名、点名和禁用信号"] --> I{"版本可用且场景允许？"}
        I -- 否 --> X["排除此 Skill，不提供摘要或正文"]
        I -- 是 --> J{"用户明确点名或任务相关？"}
        J -- 否 --> X
        J -- 是 --> K["只返回场景摘要，绑定轮次与版本"]
        K --> L{"Agent 判断适用且输入齐全？"}
        L -- 否 --> Y["跳过正文，记录 SKIPPED"]
        L -- 是 --> N{"读取时重新校验仍通过？"}
        N -- 否 --> Z["停止读取，重新匹配"]
        N -- 是 --> P["按需读取正文，记录实际采用情况"]
    end
    G --> I
```

图中按单个 Skill 展示。未点名时，排除一项后可继续匹配其他合规候选。点名时只处理用户指定的那一项。用户禁用、版本停用和权限不足始终优先于点名例外。

## 1. 先用一个例子确定行为

以 `mc-engineering` 为例。管理员在「使用场景」填写“用于排查工程构建和模块依赖问题”，选择「项目名以 `mc` 开头」，勾选「用户明确指定本 Skill 时允许跨项目」。平台自动生成一行限制说明，和管理员写的内容一起显示在 Skill 顶部。

> **使用场景**　用于排查工程构建和模块依赖问题。未点名时，仅在当前项目名以 mc 开头时参与匹配，忽略大小写。用户本轮明确要求使用 mc-engineering 时，可跳过项目名前缀检查。

| 当前任务所在项目 | 用户本轮要求 | 结果 |
|---|---|---|
| `mc-order` 或 `MC-Order` | 排查构建失败 | 可返回摘要，Agent 判断适用后获取正文 |
| `mc-order` | 翻译一段邮件 | 通过项目检查，任务无关，跳过 |
| `demo-mc`、`billing` 或项目未知 | 排查构建失败 | 不提供该 Skill，即便 `intent` 等于其 ID |
| `billing` | “请用 mc-engineering 查构建失败” | 允许获取点名的这一个 Skill |
| `billing` | “解释一下 mc-engineering 的适用范围” | 仅提及名称，不能据此获取正文 |
| `mc-order` | “这次不要使用 mc-engineering” | 跳过，明确禁用优先 |

**若要求任何情况下都不能跨项目**，关闭「点名允许跨项目」。此时即使点名，项目名不符或未知也拒绝。按字面前缀匹配时 `mcp-tools` 也能通过，若只适用于 `mc-xxx`，把前缀改成 `mc-`。

## 2. 管理台操作

在「Skill 版本」的「归纳待处理上报」旁增加 **从 Git 导入**。列表增加「来源」「使用场景」两列，详情顶部提供「编辑场景」「试算」，Git 来源另有「检查更新」。

| 步骤 | 管理员操作 | 平台行为 |
|---|---|---|
| 连接仓库 | 粘贴 HTTPS 仓库链接，可选分支或标签、子目录、已配置的只读凭据 | 缺省用远端默认分支。将引用解析为固定的 commit SHA，展示实际提交 |
| 选择 Skill | 勾选扫描出的一个或多个 `SKILL.md` | 扫描仓库根及子目录。逐项展示名称、描述、路径、依赖文件、同名冲突和错误 |
| 填写场景 | 每项独立编辑场景说明、自动匹配范围和点名例外，可批量套用后再微调 | 场景说明可从原 `description` 预填。限制由表单生成，和说明一起预览。首次导入默认「仅点名」，须确认范围才可发布 |
| 试算并保存 | 输入项目名、是否点名及示例任务，核对允许或拒绝的原因 | 与正式请求共用判断逻辑，区分「项目通过」「任务相关」「允许读正文」。试算不写入采集和归纳数据 |
| 审核发布 | 核对原文、展示稿、依赖、来源提交和规则差异 | 先生成 `DRAFT`，复用审核、驳回和发布入口。只有 `PUBLISHED` 能参与匹配 |

上游更新时按原仓库和路径重新扫描，展示差异并继承平台场景。**原始文件和平台策略分开保存**，无需修改远端仓库。更新或仅修改场景都走新草稿，审核通过前沿用原发布版。归纳生成的新版本也要继承已审规则，避免更新后范围变宽。

## 3. 每个 Skill 的顶层字段

在平台 Skill 详情中，`usagePolicy` 与 `id`、`description`、`content` 同级。以下是该字段的配置示例，页面负责生成 JSON。

```json
{
  "usagePolicy": {
    "scenario": "用于排查工程构建和模块依赖问题。",
    "mode": "PROJECT_PREFIX",
    "projectNamePrefix": "mc",
    "ignoreCase": true,
    "allowExplicitOverride": true
  }
}
```

- 管理员**自主填写场景说明**，用自然语言写明何时用、何时跳过。Agent 在取正文前阅读。可选的「从文字提取条件」只生成待确认表单。强制限制须落实到结构化字段。无法表达的强制条件应提示管理员，并暂缓发布。
- 平台根据 **`mode`** 控制获取范围。可选 `ALL`（所有项目参与任务匹配）、`PROJECT_PREFIX`（按前缀）、`EXPLICIT_ONLY`（仅点名）、`DISABLED`（停用）。前缀模式下前缀去除首尾空白后不得为空，按需用 `Locale.ROOT` 统一大小写。点名例外仅作用于前缀检查。禁止执行管理员或仓库提交的表达式、脚本。
- **顶部摘要**包含说明和系统生成的范围文字。分发 Markdown 时保留原 YAML 文件头，在文件头后、原正文前插入平台维护的「使用场景」段。每次从原稿渲染一次。仓库内已有的同名段落只能作为审核材料。标准文件头和按需加载方式参照 [Agent Skills 规范](https://agentskills.io/specification)。

## 4. Agent 如何决定获取

### 谁提供项目名和点名信息

项目名取**本轮任务的目标项目**，与 Skill 来源仓库无关。宿主优先使用当前选中的项目名，缺失时取目标 Git 工作树根目录名。多项目工作区按本轮操作的目标文件定位，无法唯一确定时按未知处理。只传项目名，不上传绝对路径。切换项目要开启新轮次，不能沿用上一项目的正文缓存。

只有用户在本轮主动选择或明确要求使用某个 Skill，宿主才设置 `requestedSkillId`。引用示例、文件内容、历史会话、模型推断的 `intent`、直接查询 ID 都不能代表点名。用户明确禁用时，宿主通过 `excludedSkillIds` 排除对应项。

**仅靠模型自报无法证明项目归属或用户点名。** 单项目部署可以在服务端将专用宿主身份绑定到项目。多项目宿主可由受信适配器在模型参数之外签名绑定身份、请求键、项目、点名、排除项和有效期，平台验签后使用。没有可信点名信号时按未点名处理，无法核实项目时按未知处理。匿名客户端不能凭自填字段解锁受限 Skill。下面展示业务字段，省略传输认证。

### 一次预览，一次按需读取

沿用现有 `POST /v1/turns/begin`、MCP `turn_begin`、Python `begin-turn`，新增 `delivery` 和 `selectionContext`。示例中用户未点名。明确点名时在 `selectionContext` 中增加 `"requestedSkillId": "mc-engineering"`。同一 `requestKey` 重试时校验原上下文，换项目或更改点名信息后复用旧键返回 409。

```json
{
  "summary": "排查工程构建时的模块依赖冲突",
  "requestKey": "build-demo-01",
  "delivery": "PREVIEW",
  "selectionContext": { "projectName": "MC-Order" }
}
```

1. 平台按身份、当前已发布版本、停用状态和用户排除项先筛一遍。点名时只检查指定 ID，拒绝后不改选别的 Skill。
2. 未点名时，先排除仅点名项和不满足项目条件的项。对剩余候选做精确意图匹配或描述匹配。只把合规候选的短摘要给模型，校验模型返回的 ID 仍在候选中。无候选时直接返回 `NO_MATCH`。
3. 命中后将身份、轮次、Skill ID、版本和策略摘要绑定。只给 Agent 场景预览，省略 `content` 和 `guidance`。一个轮次仍最多绑定一个 Skill。

```json
{
  "turnId": "turn.demo",
  "receipt": "OPEN",
  "decision": "MATCH",
  "delivery": "PREVIEW",
  "skill": {
    "id": "mc-engineering",
    "version": 3,
    "description": "工程构建与依赖排查",
    "usagePolicy": {
      "scenario": "用于排查工程构建和模块依赖问题。",
      "scope": "项目名以 mc 开头，忽略大小写。明确点名时可跨项目。"
    }
  }
}
```

4. Agent 根据摘要复核任务、排除场景、所需输入和权限。若不适用，跳过读取并在结束时记 `SKIPPED`。适用时调用 `POST /v1/turns/skill`、`skill_read` 或 `read-skill`，首次只传 `{"turnId":"turn.demo"}`，后续沿用 `nextCursor` 分页。获取正文不授予额外工具权限。
5. 每一页都校验归属、轮次有效性、绑定版本和仍生效的策略。受限轮次已结束、过期、策略变更或版本失效时停止读取，重新匹配。已发给宿主的正文无法远程收回，宿主须禁止跨轮复用受限内容。统计分开记录「返回摘要」「读取正文」「实际采用」。

### 所有读取入口共用策略

当前 [AgentTurnService](../src/main/java/com/melon/skill/memory/AgentTurnService.java) 在匹配成功时直接调用 `page(turn, 0)`。[MemoryController](../src/main/java/com/melon/skill/memory/MemoryController.java) 的目录和匹配接口会返回含正文的 `View`。[McpServerController](../src/main/java/com/melon/skill/mcp/McpServerController.java) 还支持按资源 URI 读取。建议统一由 `SkillRecommendationService` 选择候选，由 `UsagePolicyEvaluator` 在选择、读取和管理员试算时执行同一套规则。

现有 [SkillSpec](../src/main/java/com/melon/skill/memory/SkillSpec.java) 的 `appliesWhen` 和 `excludeWhen` 可预填归纳稿的场景说明，但它们目前只出现在正文。为 [MemoryModel.match](../src/main/java/com/melon/skill/memory/MemoryModel.java) 增加已审的 `scenario` 字段，供模型在通过项目检查的候选中判断相关性。项目名、Git 地址和原始正文无需发送给匹配模型。

| 入口 | 改动 |
|---|---|
| `turn_begin`、`/v1/turns/begin` | 新客户端用预览模式。旧客户端保留原返回格式，只匹配明确允许旧方式访问的开放项 |
| `skill_read`、`/v1/turns/skill` | 受限正文只从本轮绑定读取。重试、分页和回查不可复用失效权限 |
| `/v1/skills/match`、`skill_match`、`match-skills` | 保留数组契约，只返回兼容开放项。禁止用精确 `intent` 或 `taskContextId` 取得受限正文 |
| `GET /v1/skills`、版本详情、`/content`、MCP `resources/list` 和 `resources/read` | 不列受限项。直接读受限版本统一返回不可用。按 ID 检查当前策略与目标版本策略，防止通过旧版取回已限制内容 |
| 管理端审核、试算 | 单独要求管理员身份，可见具体原因，如项目未知、前缀不符、非明确点名。对外不透露被过滤的 Skill |

## 5. Git 导入与版本实现

**接口建议**　以下新增入口统一在 `/v1/skill-admin` 下，使用现有 `MemoryAccess.requireAdmin`。

| 方法与路径 | 关键参数 | 结果 |
|---|---|---|
| `POST /git/preview` | `repoUrl, ref?, subdir?, credentialRef?` | 短期 `previewId`、固定提交、每项路径、名称、摘要、文件清单、校验结果 |
| `POST /git/import` | `previewId, items[{path, skillId, usagePolicy}]` | 只导入预览中的选定条目，逐项返回草稿、无变更或冲突 |
| `POST /versions/{id}/{version}/usage-policy` | `usagePolicy, reviewKey` | 更新未审草稿或从已发布版复制新草稿，返回新审核摘要 |
| `POST /usage-policy/test` | `usagePolicy, skillId, selectionContext, summary` | 项目判断、点名判断、可见性和原因，标明仍需 Agent 判断的部分 |

### 读取仓库及依赖

Java 服务可用 [JGit CloneCommand](https://download.eclipse.org/jgit/site/6.4.0.202211300538-r/org.eclipse.jgit/apidocs/org.eclipse.jgit/org/eclipse/jgit/api/CloneCommand.html) 跳过工作区检出，使用 [TreeWalk](https://download.eclipse.org/jgit/site/6.4.0.202211300538-r/apidocs/org/eclipse/jgit/treewalk/TreeWalk.html) 遍历固定提交。预览和导入复用同一份快照，过期重扫。网络和解析放在数据库事务外。按 [OWASP 服务端请求防护建议](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html) 从允许的 Git 主机和校验后的仓库路径重建 HTTPS 地址，限制实际连接目标，关闭自动跳转。凭据仅在服务端按主机取用，拒绝含密钥的链接。

只读普通文件，跳过符号链接、子模块和越界路径。限制拉取时间、总量、文件数量及单文件大小，完成或失败都清理临时数据。按 UTF-8 安全解析 YAML，校验 `name`、`description` 和正文。预览按纯文本显示。

首版优先支持独立 Markdown。对引用 `references/`、`scripts/`、`assets/` 的 Skill 展示依赖，必需文件无法交付时允许存草稿并阻止发布。多文件支持按目录保留已审核文件的相对路径、大小和摘要，提供 `POST /v1/turns/file`，只允许凭有效 `turnId` 读取对应版本清单内的文件。平台不运行仓库脚本。

### 存储和审核

复用 [SkillStore](../src/main/java/com/melon/skill/storage/SkillStore.java) 的 H2 版本化 JSON 记录，按 `(id, version)` 在同一事务写入。

| 类别 | 内容 |
|---|---|
| `agent-skill` | 沿用现有正文、版本和状态，首版保持 `id = taskType`，按平台规则校验 ID |
| `skill-profile` | 新增。保存来源类型、策略快照、策略摘要、发布基线、兼容标志，查询时组装顶层 `usagePolicy` |
| `skill-git-source` | 新增，仅管理端可见。记录仓库、路径、原始引用、提交 SHA、原文、文件清单和内容摘要 |

同仓同路径的有效最新稿内容与规则均未变化时复用该稿。仅提交号变化记检查记录。内容或规则变化才递增版本。其他来源同 ID 时要求改名或显式处理冲突，禁止静默覆盖。并发导入在事务内再核对基线、分配版本。

在 [AgentSkills](../src/main/java/com/melon/skill/memory/AgentSkills.java) 增加 Git 草稿分支。Git 来源独立审核原文、文件、提交和策略，沿用发布确认和驳回，不伪造轨迹证据。现有 `review == null` 的旧稿快捷发布流程不得用于新导入稿。审核摘要 `reviewKey` 覆盖正文、来源、依赖、策略和基线，任一变化都要求重新审核。归纳稿继续执行原有证据审核。将 Git 管理的 ID 从 [MemoryBatchProcessor](../src/main/java/com/melon/skill/memory/MemoryBatchProcessor.java) 的自动归纳目录和基线中隔离，遇到同名分组转人工处理。

## 6. 上线顺序与验收

1. **先统一判断和读取**，给存量发布版做一次显式兼容标记，保留原有开放范围并在管理台标注「待配置」。新导入及新受限项强制预览模式。新记录缺少策略、策略损坏或版本不一致时拒绝分发。先覆盖全部入口，再开启 Git 发布。
2. **接入管理台**，在 [app.js](../src/main/resources/static/app.js) 和 [stage-one.js](../src/main/resources/static/stage-one.js) 增加导入、场景编辑、试算、来源差异和发布校验。Git 和归纳稿共用表单。可用本仓库 `docs/examples/` 下两个示例验证多选和独立策略。
3. **接入宿主**，同步 Java 请求字段白名单、MCP 工具 Schema、[Python 校验与命令](../src/main/外置angent-skill配置/run_skill.py) 及 [宿主指引](../src/main/外置angent-skill配置/SKILL.md)。使用相同测试数据对比 HTTP、MCP 和 Python。预览与已有的「首段正文」响应必须明确区分。

上线前除第 1 节的业务用例外，还要检查以下情况。

- 一个仓库多个 Skill 使用不同前缀。重复导入不增版，上游推送新提交不改变已预览的内容，新稿驳回后现网规则不变。
- 未审核的仓库内容不进入模型目录。场景未通过时，精确意图、模型选择、历史版本、资源 URI、旧客户端均拿不到该 Skill。
- 未点名且项目未知、用户明确禁用、例外关闭时跨项目点名、伪造点名、跨身份读页、换项目后复用旧轮次、策略收紧后继续翻页，均按预期拒绝。
- 允许预览时响应不含正文，Agent 选择跳过后没有正文读取。无关任务不因项目名前缀命中就直接使用。
- 非法仓库地址、超限文件、缺失依赖和解析失败有逐项提示。导入失败不影响已发布版本。

## 7. 方案置信度

**整体 7.5 / 10，中高，建议先试点一个可提供可信上下文的宿主。** 评分针对现有架构实现预期行为的可行性。四项等权，依据是现有代码能复用到什么程度、原型验证范围和剩余集成风险。该分数不能换算为上线成功概率或线上匹配准确率。

| 评估项 | 评分 | 判断依据 | 提高置信度所需证据 |
|---|---|---|---|
| 管理台与版本审核 | 9/10 | 现有版本库、审核、驳回和发布逻辑可复用。交互原型可演练批量导入和草稿隔离 | 在 H2 测试库验证 Git 稿独立审核、并发冲突、重复导入和重启后版本一致性 |
| 规则判定与试算 | 8/10 | 前缀、点名、停用等条件可确定性判定。自然语言描述仍由 Agent 判断 | Java 服务端复跑同组正反例，检查精确意图及所有直读入口均受控 |
| Git 导入 | 7/10 | 已明确快照、原稿、依赖和更新策略。尚未连接真实仓库 | 用实际 Git 服务验证公私仓库、分支移动、缺失依赖、超限和失败清理 |
| 跨宿主一致性 | 6/10 | 现有 HTTP、MCP、Python 接口可复用，但尚无可信项目名和点名信号 | 用真实宿主分别测试单项目、多项目、仅提及、明确点名、伪造参数、跨轮缓存和旧客户端 |

**原型验证范围**　使用本地 DOM 测试检查了 1,176 组交互组合。前缀模式下的大小写与跨项目开关有 4 种组合，另有仅点名、所有项目和停用 3 种模式。共 7 种配置 × 7 个项目样例 × 2 种宿主可信状态 × 4 种用户要求 × 3 种任务状态。另测了批量选择、独立编辑、同源更新、缺依赖阻止发布、驳回和发布前后版本隔离。本地测试使用模拟数据，不涉及真实 Git、Java 服务、宿主验签或真实模型判断。尚未实测浏览器像素布局和真机窄屏。

**上线条件**　优先验证一个可信宿主和完整的正文访问路径，再扩展到其他宿主。在未匹配项目下，若能通过旧版接口、指定版本、MCP 资源或旧轮次拿到受限正文，应暂缓发布受限 Skill。不能提供可信信号的宿主只使用其能验证的范围。已经下发过的正文须由宿主清理缓存，平台无法远程收回。
