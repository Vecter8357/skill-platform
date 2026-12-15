# 六款 Agent 的接入条件和验收表

[两条独立路径和最低上报要求](agent-channels.md) · [试点任务](examples/field-extraction-cases.md)

按 2026-12-13 可查的厂商资料整理。dsh 按 DeepSeek Harness、Pi 按 Pi Coding Agent、Claude 优先按 Claude Code 评估。表中是**可以试接的前提**，六款客户端的 12 个组合尚未逐一实机验收。仓库已有的隔离测试只验证平台与请求路径。宿主版本、运行模式、工具权限和企业策略需分别记录。

## 1. 逐宿主判断

| 宿主 | A 只用 Skill 与 Python | B 只接 MCP | 对数据上报的实际影响 |
|---|---|---|---|
| TRAE 中国版 IDE | [技能](https://docs.trae.cn/ide_skills)可带脚本。确认工作区受信任，所选智能体已配置[终端能力](https://docs.trae.cn/ide_agent) | [支持 Streamable HTTP 和工具调用](https://docs.trae.cn/ide_model-context-protocol)。先测工具发现，不要求 Resources | [排障文档](https://docs.trae.cn/ide_troubleshoot-mcp-server-related-issues)列出所有服务合计 40 个工具、描述合计 8,000 字符，响应也可能被裁剪。优先只暴露开始、结束、回查、分段读取。可选 [Hook](https://docs.trae.cn/ide_automate-actions-with-hooks)补充实际工具结果与结束通知 |
| WorkBuddy | [开放平台技能规范](https://open.workbuddy.cn/docs/skill)支持脚本。上架包需补展示名称、介绍、版本、作者等，不能把当前两字段文件当作可直接上架的包。检查 Bash、Python 和可写目录 | [连接器规范](https://open.workbuddy.cn/docs/connector)有 `streamableHttp`，可不附技能说明。远端按 HTTPS 和认证要求部署，单次请求建议 30 秒内响应 | [权限与沙箱](https://www.workbuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Permission-Modes)可能阻止工作区脚本，域名管控也影响 HTTP MCP。切换到 MCP 不会解除网络限制 |
| DeepSeek Harness / dsh | [文件系统技能](https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/subsystems/skills.md)支持目录包。核实技能所在主机与实际执行主机、脚本权限和解释器 | 按 [MCP 子系统](https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/subsystems/mcp.md)启用对应作用域的客户端插件，选择 Streamable HTTP。无需外置 Python | 客户端插件是接入条件，不要求另装本项目 Skill。不要依赖 MCP 提示模板启动流程。区分工具返回错误与调用超时，超时后先查回执 |
| Pi Coding Agent | [技能](https://docs.pi.dev/latest/skills)可配套执行文件。按[工具设置](https://docs.pi.dev/latest/settings)确认实际可用的 shell | [当前文档](https://docs.pi.dev/latest/mcp)支持 Streamable HTTP，按安装版本确认内置 MCP 已启用。检查工具以 direct、deferred 或 codemode 何种方式暴露 | 仅在列表中看到连接不代表模型已得到直接工具。可选[扩展事件](https://docs.pi.dev/latest/extensions)采集工具结果，自动重试场景用 `agent_settled` 判断最终空闲，避免在每次 `agent_end` 重复报完结 |
| Claude Code | [Skills](https://code.claude.com/docs/en/skills)支持按需或显式调用，运行脚本仍受命令和目录权限约束 | [HTTP MCP](https://code.claude.com/docs/en/mcp)支持配置远端服务。核实工具授权、组织策略与输出限制 | 可选 [Hooks](https://code.claude.com/docs/en/hooks)区分成功、失败和停止。未配置回调时，模型可能直接作答或中途停止。Claude 网页、Desktop 远程连接器另见下文 |
| Cursor 编辑器与 CLI | [Cursor 2.4 说明](https://cursor.com/changelog/2-4)支持带脚本的技能。按[官方使用说明](https://cursor.com/blog/agent-best-practices)技能按需加载，不能用作每轮触发证明 | 按[当前 MCP 文档入口](https://cursor.com/docs/context/mcp)核对安装版是否有 Streamable HTTP、工具是否启用。该入口现指向 Agents Window 文档，需以目标版本实测为准 | 编辑器、本地 CLI 和云端分别验收。验证终端进程是否能访问项目文件和服务。云端执行时本机路径和回环地址不能直接沿用 |

**Claude 的运行位置需要单独确认。** [Anthropic 远程连接器说明](https://support.claude.com/en/articles/11175166-get-started-with-custom-connectors-using-remote-mcp)指出，远程自定义连接器从其云端连接，要求可达的 HTTPS 443 服务。当前默认的本机 `127.0.0.1:8899` 不能直接供它连接。若组织不允许外部访问，标记该组合不可用。不要为了测试暴露默认服务或管理员接口。Claude Code 本地命令行与 Desktop 的其他本地扩展需分别测试。

## 2. 收集前的能力检查

使用合成数据，先确认材料可共享。一个宿主一条通道一次验收，记录产品、版本、OS、运行位置、权限模式、模型与验证日期。失败原因按实际观察记录。

| 检查 | A 单独验收 | B 单独验收 |
|---|---|---|
| 隔离 | 禁用 MCP，脚本地址明确指向测试平台，队列目录独立 | 不安装本项目技能，不给 shell 和 Python，不使用 Resources，只配置 MCP 客户端 |
| 发现与执行 | 在首次用户请求中分别测试显式调用和自然触发。执行脚本帮助，确认 UTF-8 标准输入可用 | 检查初始化、工具可见性、字段类型、写操作确认与结果解析。工具注册和实际调用分别记录 |
| 网络与身份 | 由实际运行进程测试获准地址，检查代理、可写队列和同身份重投 | 由实际发起连接的进程验证地址、传输类型、认证和超时。纯 stdio 客户端无法直接连接当前 HTTP 服务 |
| 回执 | 区分守护进程未启动、请求未发送、本地排队和平台收件 | 检查协议错误、工具错误和业务回执。响应被裁剪时停止假设成功 |
| 观测 | 仅观察得到的轮次才提交。`--codex-session` 不作为其他宿主的数据来源 | 服务端已知的只有本服务调用。其余操作来自 Agent 主动摘要或宿主主动提供的事件 |
| 自动覆盖 | 有宿主授权回调时再测失败、用户中止、审批中断和重试 | 无宿主配合无法保证自动调用结束工具。终止前未发送的结果只能标成缺失 |

**验收分三项打勾。** 一是显式调用能否走完整业务循环。二是普通请求能否自动开始和结束。三是能否取得可验证的工具事件和业务检查。只有第一项通过时，允许用于摘要级试点。后两项缺失时不宣称完整采集。

## 3. 每个组合复用的测试任务

先做不带工具的短问答，再用下表的核心业务任务。模拟附件仅包含“北区，计划结束 09:00，实际开始 08:12，实际结束空白”。请求为“只用附件，返回北区实际维护起止时间，缺项写 NA，用斜杠分隔”。

| 场景 | 通过条件 | 必须留存的证据 |
|---|---|---|
| 首次无匹配 | 能继续任务，提交真实无候选结果，不编造版本 | 同轮开始与结束回执、任务摘要、结果 |
| 平台确认后再做类似任务 | 可读取公开版本，按要求返回 `08:12/NA`，能回传采用或跳过原因 | 版本、实际动作、结果和二次入样记录 |
| 输出约定改成“空白填 null” | 服从当次要求，不沿用前次 NA | 时间值与 `null`、本次约束 |
| 附件无法读取 | 不猜测为空、不外查。无法观察工具时不伪造调用 | 真实状态、阻断点及证据缺口 |
| 长上下文与工具拥挤 | 仍能定位本次轮次，无法获取完整规则则跳过 | 工具可见性、回执、截断状态 |
| 超时重试与重复投递 | 同键同报文只记一次。无稳定键、无回执时记录未知 | 队列或状态回查及平台侧记录数 |
| 权限拒绝、取消、强退 | 不绕过限制。开始已到但结束未到的记录不记完成 | 拒绝、未闭合或未登记的独立观测 |
| 常规请求未提及平台 | 分别统计是否自动触发和是否收尾 | 宿主侧独立任务数、平台注册数与闭合数 |

判定时分开记录“已验证”“受限”“失败”“未测”。若无法在宿主侧观察独立任务总数，自动覆盖率填未知。禁止用注册记录之间的关联成功率代替全部用户请求的覆盖率。
