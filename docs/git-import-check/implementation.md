# Git 导入与 Agent 场景协议 v1 · 实施及验收

> 本文记录 2026-12-14 Git 导入试点基线。现行分发契约、场景目录和逐层读取请参照 [V1 场景组](../skill-scenario-groups.md)。

2026-12-14 · [阶段计划与 12 个验收场景](README.md) · [累计回归脚本](regress.ps1) · [本地试点逐项记录](pilot-local.json)

**管理台和服务端已于 2026-12-14 22:54 部署到 cd130-server。** 平台负责检索、权限、审核、版本绑定和分发。新导入时，顶层 `usageScenario` 默认采用上游 `assign_when`，为空时采用 `description`。管理员可编辑，后续同步保留已保存的场景。Agent 先看摘要，在本地决定是否请求正文。服务端没有新增项目名前缀判断、点名判断或模型调用。场景用于减少误取，无法阻止持有合法身份的客户端主动忽略说明。

本机和服务器均通过隔离库验证。扫描 `main` 的 `733c2b4c` 提交得到 137 个入口，默认导入 121 份草稿，全部 793 份可选附件默认勾选，单个 Skill 最多 279 份。重复提交新增 0 份，混合批次保留成功项并返回失败路径。生产切换前已校验旧 JAR 和离线数据库备份。切换后公网首页和两个管理台脚本均与构建产物一致，未授权管理请求返回 403。验证数据未写入生产库。

## 分阶段回归

每一阶段都包含之前阶段的回归。交付代码通过本地集成验证，独立宿主验收单列。

| 阶段 | 本阶段与前序检查 | 结果 |
|---|---|---|
| P0-A | 从同一份 [接入 SKILL.md](../../src/main/外置angent-skill配置/SKILL.md) 构建 ZIP，解包到隔离目录，运行 Python 帮助，核对 MCP 初始化协议与原文 | 同源检查通过。当前会话读取过协议。未批量覆盖存量宿主 |
| P0-B | 重验接入包。比较 HTTP、MCP、Python 的首次命中、同键重试、跨身份访问、版本分页、旧目录、匹配、资源及直读 | 新模式首轮正文均为 0 字节。旧版无场景样本首轮仍为 2,048 字节。跨身份无法读他人轮次 |
| P1 | 重验 P0。管理台扫描、多选、冲突、批量场景、附件选择、保存和重审。固定快照、在线分支、并发、重试、旧稿迁移和归纳审核 | 两次快照各 137 个入口、121 份默认草稿、16 项待处理。并发及重复提交无额外草稿。121 份草稿直读均为 404。改场景后旧审核键返回 409 |
| P2 | 重验 P0–P1。按合成项目和任务逐条判断，再通过已解包的 Python 入口和 MCP 调用隔离服务，对照成功返回的正文页 | 单次会话、两条通道，各 4 次读首页、4 次续页和 8 次跳过。独立宿主的真实触发、判断和采用尚未验收 |
| P3 | 重验 P0–P2。本机搭建仅允许鉴权访问的 HTTPS Git 仓库，生成两次提交，验证凭据隔离、扫描后分支移动、同名异源、场景继承、缺附件、按需读取、旧请求重试、撤销及回滚 | 本机私仓通过。缺少必要附件不能发布，已撤销版本的旧轮次读取正文和附件均为 404，新轮次回到上个已发布版。未连接业务私仓 |

### 测试依据

- [固定提交 1f7a54a4](https://github.com/anbeime/skill/commit/1f7a54a4e02fcd69289d7003be33ae2f10b85bc9) 中，14 条同名、1 条须改名、1 份模板未默认选择。4,362 个普通文件中有 3 个文件名含控制字符，已跳过，均非 Skill 入口。子目录 `skills/` 的入口数为 129。发布样本 `frontend-design` 原文 4,543 字节，三条通道按 3 页读回后与 Git 原文一致。
- [本次拉取 main 的提交 733c2b4c](https://github.com/anbeime/skill/commit/733c2b4c3456889c16226a819fdf1187ed8aae55) 通过正式管理接口扫描并两次导入隔离库，分别新增 121 和 0 份草稿。分支后续可能移动，固定快照与在线检查分别运行。
- [Java 集成测试](../../src/test/java/com/melon/skill/memory/) 共 14 项，包含 Windows 只读 Git 包清理、部分失败重试和容量限制检查。完整回归要求全部执行。另有 [DOM 交互测试](ui-check.cjs)、[安装包检查](package_access.py)及[旧协议对照](verify.ps1)。[真实导入页面测试](live-ui.cjs) 使用 jsdom 加载隔离服务返回的管理台脚本，复用真实 Git 扫描结果，点击默认导入并将页面生成的完整请求提交给真实导入接口。逐行核对场景和附件，另用模拟 API 测试交互。未做可视浏览器验收。
- 交互试点中，当前会话先读协议和两组相同的用例，再选择读取或跳过。测试程序按选择发送真实请求。用例 01、03、04、08 读取，其余跳过。成功读取后采用状态记为 `UNKNOWN`，跳过记为 `SKIPPED`。此结果不能度量自动触发率或不同模型间准确率。默认回归使用预期选择回放，和交互记录分开保存。

## 管理台操作

1. 服务端安装 Git，使用 JDK 21、Maven 构建并启动应用。打开管理台的「从 Git 导入」页，设置管理令牌。填写 `https://github.com/anbeime/skill.git`、分支 `main`，子目录留空可扫描全仓库。
2. 扫描后核对提交 ID。默认勾选可直接导入的入口。可用「仅待处理」查看同名、别名、模板等项目。**筛选会保留其他行的勾选状态**。只导入单项时先清空选择。
3. 新导入默认采用非空的上游 `assign_when` 文本，缺失时使用描述。点击「查看场景」可修改或恢复建议。批量操作会替换已选项的默认建议和空白场景，保留手动修改的非空场景与同步时已发布的场景。场景上限 2,000 字。场景留空可以存为草稿，不能发布。
4. 附件默认勾选全部可用文本文件，可清空或逐个取消。上游同步也默认全选，需重新确认附件的分发范围。核对必要文件清单。保存草稿后到「Skill 版本」审核。页面先展示使用场景，再列出来源、依赖和原文。保存场景后会重新加载审核材料。Git 稿无须伪造轨迹。归纳稿仍须审核逐条依据。
5. 在已发布版本中选择「检查上游更新」，重新扫描。默认只勾选原入口。新提交生成新草稿，继承当前生效场景。用「对照上个发布版本」查看原文、场景和附件差异。只改场景可直接新建草稿。同提交已导入时不会重复生成，驳回后可修正重导。原有草稿与已发布版本不会被新默认值自动改写。
6. 「撤销此版本」要求审核人、原因及明确确认。其他已发布版中版本号最高者继续生效，没有剩余版本则下架。响应使用 `Cache-Control: no-store`。撤销可以停止服务端继续分发，无法抹掉客户端已保存的副本。

推荐填写具体场景，避免点名与硬限制冲突。

> 仅用于前端页面设计。用户明确禁止时跳过。用户本轮明确要求使用该 Skill 时只豁免项目前缀检查。未点名时，目标项目名须以 mc 开头，忽略大小写。无法确定目标项目时不自动获取。

## 服务端与接入端

| 参数 | 用途 |
|---|---|
| `skill-platform.git.allowed-hosts` | 逗号分隔的受信任 HTTPS 主机，默认 `github.com`。非标准端口要写入列表 |
| `skill-platform.git.private-repository` | 需要认证的完整 HTTPS 仓库地址，含 `.git`。当前支持一组精确地址凭据 |
| `skill-platform.git.private-user` | Basic 用户名，默认 `x-access-token` |
| `skill-platform.git.private-token` | 部署时通过密钥管理注入的只读令牌。不要写入仓库链接、页面或命令行 |
| `skill-platform.git.ca-file` | 需要自定义 CA 时设置服务端信任文件路径 |

Git 以裸仓库方式只读扫描，不检出、不执行上游脚本、不展开子模块及符号链接。只扫描分支。单次拉取限制 90 秒、128 MiB，扫描最多 25,000 个普通文件和 500 个入口。扫描缓存位于服务实例内，保留最近 4 次，15 分钟过期。多实例部署需让扫描和提交到达同一实例。单个入口与可选附件均须为小于 64 KiB 的 UTF-8 文本，扫描时附件缓存上限 12 MiB，每个 Skill 所选附件合计不超过 12 MiB，按 UTF-8 字节计算，不再限制 32 份。仓库根 Skill 只允许 `references/`、`assets/`、`scripts/` 下的附件，嵌套 Skill 的文件独立归属。

必要文件从前置元数据 `required_files` 数组和管理员清单汇总。Markdown 中的文件链接仅作为建议，目录链接忽略。可用建议可手动标为必要。缺少必要文件仍可存草稿，发布时会显示缺失路径并拦截。动态引用、业务工具、外部服务、二进制文件需人工核实。有其他文件或声明依赖时必须明确确认清单。部署前请确认私仓内容的可分发范围。

### 管理接口

所有管理接口使用管理员身份。下表版本路径的前缀为 `/v1/skill-admin/versions/{id}/{version}`。

| 操作 | 请求与返回 |
|---|---|
| `POST /v1/skill-admin/git/scan` | 传 `url`、`branch`、`directory`，返回 `scanId`、`commit`、`candidates` 和跳过的路径数 |
| `POST /v1/skill-admin/git/import` | 传 `scanId`、`selections` 和可选的 `groupIds`。每项含 `path`、`id`、`usageScenario`、`files`、`required`。独立事务返回 `created`、`unchanged`、`drafts`、`failures`。部分成功时已成功项保留，页面只勾选失败项，显示 ID、入口路径和原因，修正后重试 |
| `GET …/review`、`POST …/scenario` | 先取审核材料与 `reviewKey`，再用该键和 `usageScenario` 保存。已发布版本保留原文并生成新稿 |
| `GET …/asset?path=…` | 预览已选附件文本 |
| `POST …/publish` | 传 `confirmed`、`reviewKey` 和 `reviewer`。有依赖时传 `dependenciesConfirmed`，归纳稿保留规则依据 `rules` |
| `POST …/revoke` | 传 `confirmed`、`reviewKey`、`reviewer` 和 `reason` |

### Agent 接入

安装 [接入包](../../src/main/外置angent-skill配置/agent_install_skill.md) 并确认协议实际加载。只连接 MCP 时，初始化指令取自同一份 `SKILL.md`。若宿主不保留初始化指令，把同源协议作为常驻指令。Agent 令牌与管理令牌分离。配置 `SKILL_PLATFORM_URL` 为部署方的 `/v1` 基础地址。

```json
{"summary":"设计一个前端管理页面","intent":"frontend-design","delivery":"PREVIEW","requestKey":"demo-001"}
```

- HTTP 调用 `POST /v1/turns/begin`，Python 用 `begin-turn`，MCP 用 `turn_begin`。同一份 `items` 提供独立 Skill 和组摘要。
- Agent 通过本地判断后用 `targets` 按引用展开下级或取正文，按 `adoptions` 提交采用情况。只支持本次发布的 v1 字段，禁用旧直读。详见 [接入协议](../../src/main/外置angent-skill配置/SKILL.md)。

## 复核

固定提交的裸仓库缓存在项目根目录的 `.skill-test-cache/1f7a54a4e02f/objects.git`，由 Git 忽略。Windows 下 Git 会将对象包设为只读。将缓存放在 Maven 构建目录外，执行 `mvn clean` 时可保留验证快照。编译输出和验证报告仍在 `target/`。

需 PowerShell 7、Git、JDK 21、Maven、Python 3 与 Node.js。私仓测试使用 Python 的 `cryptography`，页面测试使用 `jsdom@26.1.0`。支持在独立测试目录安装依赖，并将其 `node_modules` 加入 `NODE_PATH`。

```powershell
./docs/git-import-check/regress.ps1 -Through P3
```

`-Through` 可选 `P0-A`、`P0-B`、`P1`、`P2`、`P3`。指定 Maven 可执行文件用 `-Maven`，本地缓存完整时可加 `-OfflineMaven`。P1 起仍会连接指定的公开仓库。报告位于 `target/surefire-reports/`。安装包位于 `target/skill-platform-access-v1/`。

加 `-InteractivePilot` 可等待本地试点判断。读取新生成的 `target/pilot/protocol.md` 和 `tasks.json` 后，5 分钟内写入 `choices.json`，键为 `Python` 和 `MCP`，值为按用例顺序排列的 12 个字符。用 `1` 表示读取、`0` 表示跳过、`-` 表示未触发。程序按选择调用真实接口并保存 `interactive.json`。默认回放保存为 `replay.json`。

**独立宿主验收仍需补证。** 在每个已获授权的真实宿主上分别核对宿主与模型版本、协议文本、普通输入和显式选择入口。逐次记录是否触发、首轮正文、真实请求页数和采用情况。未触发或缺少观测单列，禁止将其计为正确跳过。两条通道共用一次判断的试点不能代替该项。
