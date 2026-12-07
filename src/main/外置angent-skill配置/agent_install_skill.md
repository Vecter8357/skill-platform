# 在其他电脑安装 Skill Platform

1. 将 `SKILL.md`、`run_skill.py` 和 `references/` 一起复制到目标宿主扫描的 `skill-platform/` 目录。逐轮流程以 [SKILL.md](SKILL.md) 为准。
2. 安装 Python 3.9+，在启动 Agent 的环境中设置 `SKILL_PLATFORM_URL`，值为该电脑可访问且以 `/v1` 结尾的平台地址。服务与 Agent 分别运行在不同电脑时，填服务所在电脑的可达地址。需要任务与决策上报及经验检索时，在服务端启用 `SKILL_MEMORY_ENABLED=true`。
3. 将下面的常驻规则追加到目标宿主每轮实际加载的全局指令文件或常驻规则配置中，例如接入时选用的 `AGENTS.md` 或 `GEMINI.md`。如果宿主要求按路径打开 Skill，在该宿主的规则中引用安装后的 `SKILL.md`。

> 每轮收到用户请求时，包括简短问答和续问，先读取并执行已安装的 `skill-platform/SKILL.md`。处理主任务前完成任务上报、Skill 匹配和经验检索，将适用结果用于本轮，最终回复前关联同一任务上下文提交实际决策。宿主已执行的步骤复用其结果，平台故障时按 Skill 的回退规则继续。

技能描述帮助按需发现，常驻规则提高逐轮触发率。需要由运行时固定触发时，在开始回调中做上报、匹配和检索，把结果交给本轮 Agent，在结束回调中收集并上报实际决策。 [宿主回调配置](references/host-trace.md#自动上报)

## 安装后验证

在已安装的 `skill-platform/` 目录中运行，使用与宿主相同的环境。

```powershell
$script = (Resolve-Path -LiteralPath './run_skill.py').Path
python -X utf8 "$script" --help
python -X utf8 "$script" list-skills
```

- 采用常驻规则接入时，发起一轮简短问答，检查宿主调用记录中主任务前的 `report-task`、`match-skills`、`search-memory`，以及最终回复前的 `report-decision`。任务与决策都应返回 `RECEIVED`，决策请求应使用同轮任务回执里的 `taskContextId`。
- 用一个已发布且具有合法输入的只读 Skill 再发起一轮，检查本轮实际使用执行输出。若平台有相应正式经验，同时检查经验是否影响了工具选择、参数准备或校验步骤。测试空白规范化时，意图为 `normalize-text-whitespace`，能力为 `text.normalize` 版本 `1`。保留获准用于测试的 `text` 输入中的原始空白，核对 `output.text`。
- 检查候选为空时仍完成主任务并关联决策。匹配或检索为空是有效结果。若服务不可达，检查有效报告是否保留在本地队列。 [报告重投](references/task-context.md)
