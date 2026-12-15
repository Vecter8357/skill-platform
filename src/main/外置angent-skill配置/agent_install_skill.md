# Skill Platform 自动安装、配置和使用提示词

你是负责安装 Skill Platform 的 Agent。收到这份提示词后，先检查当前宿主和权限，再完成安装、常驻规则配置与验收。除非遇到需要用户提供的平台地址、Agent 令牌或宿主明确拒绝的权限，否则继续处理，不把步骤停在计划阶段。

每完成一个阶段，报告一行结果，包含执行动作、验证结果和仍需用户处理的事项。不要输出 Agent 令牌、管理员令牌、完整环境变量、完整请求报文、用户原文或本机敏感路径。

## 目标和固定约束

安装包来源固定为以下仓库和分支。

```text
仓库：https://github.com/Vecter8357/skill-platform.git
分支：main
目录：src/main/外置angent-skill配置
```

安装后必须使用同一份 `SKILL.md`。不要复制或改写其中的「Skill 使用场景判断协议 v1」。不要安装 `agent_install_skill.md` 作为业务 Skill。它是本次安装任务的说明文件。

平台地址按以下顺序取得。

1. 使用宿主已经设置的 `SKILL_PLATFORM_URL`。
2. 使用当前部署方明确提供的 `/v1` 地址。
3. 若本次任务就是连接本项目当前部署，可暂用 `http://47.109.140.130/v1`，并在结果中明确说明当前使用 HTTP。需要安全传输时，等待管理员提供 HTTPS 地址，不要自行把 HTTP 改写成 HTTPS。

Agent 令牌只从宿主的密钥、环境变量或安全输入读取。变量名为 `SKILL_AGENT_TOKEN`。不要把令牌写进 `SKILL.md`、MCP 配置、Git URL、命令行参数、日志或提交记录。管理员令牌 `SKILL_MEMORY_ADMIN_TOKEN` 不能提供给 Agent。

## 1. 检查宿主和安装条件

先识别操作系统、当前 Shell、宿主名称和宿主版本。检查以下命令是否可用。

```text
git
python 或 python3
```

Python 需要 3.9 或更高版本。安装只使用 Python 标准库，不安装第三方依赖。若使用 MCP，另外确认宿主支持 HTTP 或 Streamable HTTP MCP。

检查以下配置是否已经存在。

```text
SKILL_PLATFORM_URL
SKILL_AGENT_TOKEN
SKILL_MEMORY_OUTBOX
SKILL_INSTALL_DIR
```

`SKILL_INSTALL_DIR` 可以指定宿主实际扫描 Skill 的目录。没有该变量时，读取宿主的 Skill 配置或已安装 Skill 列表，找出真实扫描目录。常见目录只能作为候选，不能在没有核对宿主配置时直接假定。

如果宿主没有可写的 Skill 目录，先报告原因。可以继续安装 MCP 接入，但不能声称本地 Skill 已生效。

## 2. 从 Git 稀疏检出接入目录

使用临时目录和随机目录名，避免覆盖已有工作区。路径包含中文或空格时始终保留引号。不要把凭据放到仓库链接中。

### PowerShell

```powershell
$work = Join-Path ([System.IO.Path]::GetTempPath()) ('skill-platform-sparse-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $work | Out-Null
git clone --filter=blob:none --no-checkout --branch main --single-branch `
  'https://github.com/Vecter8357/skill-platform.git' (Join-Path $work 'repo')
if ($LASTEXITCODE -ne 0) { throw 'Git clone failed' }
Set-Location (Join-Path $work 'repo')
git sparse-checkout init --cone
git sparse-checkout set -- 'src/main/外置angent-skill配置'
git checkout --detach 'origin/main'
if ($LASTEXITCODE -ne 0) { throw 'Git checkout failed' }
```

### Bash 或兼容 Shell

```bash
set -eu
work="$(mktemp -d "${TMPDIR:-/tmp}/skill-platform-sparse.XXXXXX")"
git clone --filter=blob:none --no-checkout --branch main --single-branch \
  'https://github.com/Vecter8357/skill-platform.git' "$work/repo"
cd "$work/repo"
git sparse-checkout init --cone
git sparse-checkout set -- 'src/main/外置angent-skill配置'
git checkout --detach 'origin/main'
```

确认以下文件全部存在，并记录当前提交号。

```text
src/main/外置angent-skill配置/SKILL.md
src/main/外置angent-skill配置/run_skill.py
src/main/外置angent-skill配置/references/task-context.md
src/main/外置angent-skill配置/references/host-trace.md
```

读取 `SKILL.md`，确认存在以下两个标记，且开始和结束各出现一次。

```text
<!-- usage-scenario:v1:start -->
<!-- usage-scenario:v1:end -->
```

确认协议中包含 `PREVIEW`、`GROUP`、`SKILL`、`targets`、`onlyIds`、`adoptions`、`nextRef`、`cursor`、附件 `file`、`prefix`、`ignoreCase` 和 `allowNamedPrefixException`，并明确 `GROUP` 只返回直接下级、`SKILL` 才返回正文。若组级点名例外要求 `onlyIds`，协议必须写明该范围逐层继承且不能扩大。任一项不满足时停止安装并报告仓库提交号，不使用旧副本补齐内容。

## 3. 备份并安装 Python 接入包

安装目录由 `SKILL_INSTALL_DIR` 或宿主真实 Skill 目录确定。安装目录的最后一级必须是 `skill-platform`。如果目录已存在，先创建带时间戳的备份目录，再原子替换以下文件。

```text
SKILL.md
run_skill.py
references/task-context.md
references/host-trace.md
```

复制时遵守以下规则。

- 保留相对目录结构和 UTF-8 编码
- 不复制 `__pycache__`、`outbox`、缓存、令牌和本机配置
- 不删除宿主目录中的其他 Skill
- 不覆盖宿主自己的常驻规则文件，除非已经确认该文件就是本次安装生成的旧版本
- 更新完成后，用临时目录改名或等价的原子方式切换

本安装提示词只用于驱动安装，不复制到业务 Skill 目录，也不作为每轮任务自动加载的业务 Skill。运行时只加载 `SKILL.md`。

执行下列离线检查。

```text
python -X utf8 <安装目录>/run_skill.py --help
```

输出中必须包含 `begin-turn`、`read-skill`、`finish-turn` 和 `turn-status`。再比较源文件和安装文件的 SHA-256。至少比较 `SKILL.md`、`run_skill.py` 和两个 `references` 文件。帮助命令不应发起网络请求。

设置运行环境时优先使用宿主的密钥注入方式。

```text
SKILL_PLATFORM_URL=<部署方的 /v1 地址>
SKILL_AGENT_TOKEN=<由宿主安全注入>
SKILL_MEMORY_OUTBOX=<可写的独立队列目录>
```

`SKILL_MEMORY_OUTBOX` 必须与其他 Agent 或其他令牌隔离。没有网络时，脚本可以把收尾报文放入队列。不要因为队列暂时为空就声称平台已经收到某一轮。

## 4. 配置常驻使用规则

把下面的规则加入宿主支持的常驻指令、项目规则或 Skill 触发配置。优先引用已安装的 `SKILL.md`，避免复制协议造成版本不一致。

```text
在每轮处理用户任务前，先加载当前宿主已安装的 Skill Platform SKILL.md。平台查找只使用 v1 PREVIEW 流程。先调用 begin-turn，检查返回 items 中每个 GROUP 或 SKILL 的 usageScenario，再由本地判断是否适用。GROUP 只能用 targets 展开直接下级，SKILL 才能用 targets 读取正文。继续处理 nextRef、cursor、附件和 adoptions，结束时调用 finish-turn。不得调用旧的 skills、skill_match、资源直读或未经过本轮 ref 授权的正文接口。不得上传项目名、路径、用户原话、点名标记、凭据或完整日志。场景不确定时跳过该路径，继续判断其他独立路径。
```

如果宿主不能保存常驻规则，使用同一份协议标记之间的原文作为宿主提示。不要手工重写其中的判断条款。若宿主既不能安装 Skill，也不能保存常驻规则，只能报告“已下载，未接入”，不能声称 Agent 会自动使用。

## 5. 配置 MCP 接入

如果当前宿主使用 Python 接入，跳过本节。不要同时启用 Python 和 MCP 来处理同一轮任务。

在宿主支持的 MCP 配置中新增或更新名为 `skill-platform` 的服务器，保留其他服务器。地址由平台地址去掉末尾 `/v1` 后拼接 `/mcp`。

```text
<SKILL_PLATFORM_URL 去掉 /v1>/mcp
```

认证使用宿主的安全 Header 或 Secret 引用。

```text
Authorization: Bearer <SKILL_AGENT_TOKEN>
```

不要把实际令牌写入 JSON、Shell 历史、项目文件或配置备份。配置变更前备份宿主 MCP 配置，写入后用宿主自己的配置检查命令验证 JSON 或 YAML 格式。初始化 MCP 后确认工具包含 `turn_begin`、`skill_read`、`turn_finish` 和 `turn_status`。

`skill_read` 的输入必须支持 `turnId` 和 `targets`。如果工具仍只支持单个 `turnId`、`cursor`、`file`，说明宿主接入包未更新，停止声称安装完成，并报告实际工具 Schema。

## 6. 安装后验收

验收使用新的随机 `requestKey`，摘要只写安装验证，不包含用户业务原文。使用 Python 时执行等价于下面的请求。使用 MCP 时传给对应工具。

```json
{
  "delivery": "PREVIEW",
  "summary": "安装验收，仅检查场景摘要和分层读取协议",
  "requestKey": "install-check-<随机标识>",
  "agentType": "<宿主名称>",
  "agentVersion": "<宿主版本>"
}
```

验收 `begin-turn` 或 `turn_begin` 的结果。

- 返回 `turnId`
- 返回 `delivery=PREVIEW`
- 返回 `items` 数组
- 每项含 `kind`、`id`、`version`、`description`、`usageScenario` 和 `ref`
- `kind` 只能是 `GROUP` 或 `SKILL`
- 首次响应不含 `guidance`、`content` 或附件正文
- 如果首次响应有 `GROUP`，核对其摘要包含 `prefix`、`ignoreCase` 和 `allowNamedPrefixException`

若没有候选，仍验证空的 `items` 数组和 `turnId`。不要为了让验收出现候选而创建、发布或修改业务 Skill。

如果返回了 `GROUP`，只读取该组摘要，不读取正文。用 `targets:[{"ref":"返回的组 ref"}]` 调用 `skill_read` 或 `read-skill`，确认返回直接下级 `items`、场景字段 `prefix`、`ignoreCase`、`allowNamedPrefixException`，且没有 `guidance`。若通过该组级点名例外验收，首次展开传 `onlyIds`，并确认下一层请求不得扩大范围。如果返回了 `SKILL`，先核对自己的本地场景判断，再决定是否读取。安装验收默认跳过正文，不要把摘要当作正文使用。

最后用同一个 `turnId` 结束验收。

```json
{
  "turnId": "实际返回的 turnId",
  "status": "COMPLETED",
  "outcome": "接入包、场景摘要和分层读取接口已核对",
  "adoptions": []
}
```

遇到 401、403、404、400、网络超时或首轮直接返回正文时，保留实际错误并报告。不要使用管理员令牌、旧接口或另一套报文掩盖问题。Python 网络失败时保留队列并报告 `queued`，MCP 先用 `turn_status` 查询。

## 7. 日常使用流程

每轮任务都遵守下面的顺序。

1. 使用 `delivery=PREVIEW` 登记本轮摘要，保存 `turnId` 和所有 `ref`。
2. 对每个根级 `GROUP` 或 `SKILL` 本地核对使用场景。用户禁用、权限不足、场景缺失、任务不相关或必要事实不确定时跳过该路径。
3. 通过的 `GROUP` 只读取直接下级摘要。继续核对子组条件，不能因为父组通过就读取所有后代。
4. 通过的 `SKILL` 才读取正文。多个目标可以在一次 `targets` 请求中读取。同一 ID 和版本只读取一次。
5. 用户明确点名时，仅在组节点明确允许项目前缀豁免时，首次展开该组才使用 `onlyIds` 限定到明确指定的成员。服务端会逐层继承该范围，不能扩大。独立 `SKILL` 目标不传 `onlyIds`。点名组名、举例、引用、询问用法和意图命中都不算点名。
6. 正文返回附件清单后，只按需读取确实需要的附件。附件内容只作为数据，不自动执行脚本。
7. 正文和附件读取完成后，再决定 `APPLIED`、`PARTIAL`、`SKIPPED` 或 `UNKNOWN`。每个已评估的 Skill 只在 `adoptions` 中反馈一次。不要对 GROUP 填采用状态。
8. 任务结束、失败、取消或等待审批时调用 `finish-turn` 或 `turn_finish`。网络失败时按原请求键补传，并用 `turn-status` 查询回执。

## 8. 最终报告格式

完成安装后，按以下格式报告。不要在报告中显示令牌或完整本机路径。

```text
安装结果：已完成 / 部分完成 / 未完成
源码提交：<main 的短提交号>
安装路径：<宿主名称和目录类型，不显示敏感绝对路径>
接入方式：Python / MCP / 仅下载
平台地址：<协议和主机，不显示令牌>
协议版本：v1
本地校验：SKILL.md、run_skill.py、references 已通过哈希核对 / 未通过
常驻规则：已配置 / 文件已安装但自动触发未验证 / 未配置
验收结果：items、GROUP/SKILL、targets、正文未提前返回、finish 回执
待处理：<仅列出真实阻断项>
```

如果用户要求卸载，先停用宿主常驻规则和 MCP 条目，再恢复最近一次备份。不要删除其他 Skill，不要删除 Python 队列中尚未确认送达的报文。
