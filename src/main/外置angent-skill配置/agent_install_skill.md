---
name: skill-platform-all
description: 接入本机 Skill Platform 客户端：上报本轮任务摘要、匹配并执行只读 Skill、提交决策摘要，查看技能清单、检索经验、补投队列与连通性排查。
---

# skill-platform-all

# Skill Platform 接入

本机 Skill Platform 客户端的宿主侧入口。权威协议在 `D:\HarnessEngineering\skill-platfrom\SKILL.md`，
本文件只保留可执行的入口、逐字命令与自检步骤；两者冲突时以 D 盘那份为准，并回来同步本文件。

## 权威来源

- **权威说明**：`D:\HarnessEngineering\skill-platfrom\SKILL.md`（每轮开工前先读）
- **执行脚本**：`D:\HarnessEngineering\skill-platfrom\run_skill.py`
- **协议细节**：
    - `D:\HarnessEngineering\skill-platfrom\references\task-context.md` — report-task / report-decision 报文格式
    - `D:\HarnessEngineering\skill-platfrom\references\host-trace.md` — host-trace 自动上报与关联字段

## When to Use

任何对话均需要触发

## Procedure

命令逐字照抄，注意 `-X utf8` 与脚本绝对路径。

### 0. 前置：Python 与地址

```powershell
python --version
$env:SKILL_PLATFORM_URL = "http://127.0.0.1:8899/v1"
```

默认地址 `http://192.168.101.37:8899/v1` 常被拒绝（`WinError 10061`）。服务只监听回环时必须覆盖为
`http://127.0.0.1:8899/v1`，**末尾保留 `/v1`**。外部发现、执行、上报接口均无需令牌。

### 1. 开始前上报任务

```powershell
$json = '{"schemaVersion":1,"reportId":"report-<唯一短标识>","intent":"<意图>","task":{"summary":"<不超过240字脱敏摘要>"},"constraints":[]}'
$json | python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" report-task
```

记录返回的 `taskContextId`。摘要只写任务目的；业务原文、个人信息、凭据、绝对路径留在宿主。
`constraints` 只填用户明确提出且协议支持的 `code`（`USE_PASTED_TEXT_ONLY`、`PRESERVE_LINE_BREAKS`、
`COLLAPSE_LINE_BREAKS`、`RETURN_RESULT_ONLY`），最多 12 条，`level` 取 `REQUIRED` 或 `PREFERENCE`，无约束传 `[]`。

### 2. 匹配已发布 Skill

```powershell
Set-Content -Path "$env:PI_SCRATCH_DIR\empty.json" -Value '{}' -Encoding UTF8
python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" match-skills <意图> --input-file "$env:PI_SCRATCH_DIR\empty.json"
```

意图无法确定时用 `agent-task`。只有格式和字段已明确、可以交给平台时才传业务输入，否则传 `{}`。
用户点名 Skill 时用 `skill-info <ID> <版本>` 核对所指版本。

- `AUTO` 且唯一可自动执行的候选：可加 `--automatic --intent <意图>` 直接执行。
- `SUGGEST`：`skill-info` 核对版本后按用户选择执行。
- `CONFIRM`：说明需要审批并等待结果。
- 返回 `[]`：**无可执行 Skill，直接继续完成用户主任务**，不阻塞、不报错。

### 3. 执行 Skill

```powershell
python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" run <ID> <版本> --input-file "$env:PI_SCRATCH_DIR\<input>.json"
python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" run-status <runId>
```

执行前确认 `status=ACTIVE`、`readOnly=true`、`executable=true`，按 `definition.inputSchema` 准备输入。
`COMPLETED` 取 `output`，其他状态如实反馈。重试同次执行时保留原输入、版本与轨迹标识，
并用 `--request-id` 复用原请求 ID。

### 4. 按需检索经验

```powershell
python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" search-memory <意图> --capability <能力ID> <版本>
```

有硬性要求时可加 `--require-constraint <CODE>` 筛选已验证这些要求的发布经验；
平台启用相似检索后可加 `--query <脱敏任务描述>`。

### 5. 结束后上报决策

```powershell
$d = '{"schemaVersion":1,"reportId":"decision-<唯一短标识>","taskContextId":"<步骤1返回的ID>","decisions":[{"action":"<不超过120字>","basis":"<不超过160字>"}],"outcome":"<不超过160字>"}'
$d | python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" report-decision
```

提交 1 至 6 条实际发生的动作，依据限于用户明确要求、工具契约、实际回执、验证结果，复用步骤 1 的
`taskContextId`。未执行 Skill 或执行失败时，如实记录实际采用的处理方式和结果。

### 6. 仅做空白规范化时

意图 `normalize-text-whitespace`，能力 `text.normalize` v1。把用户原文**及空白原样**放进执行输入的
`text` 字段；仅在用户明确提供文件路径时才读文件。成功后按本轮要求返回 `output.text`。

## Pitfalls

- **漏设地址**：不设 `SKILL_PLATFORM_URL` 会连 `192.168.101.37` 并报 `WinError 10061`；设了但丢掉 `/v1` 会 404。
- **误判文件乱码**：PowerShell `Get-Content` 默认按 ANSI 解码，UTF-8 中文会显示成 `鎶€鑳借矾寰?`。核对内容用 Read 工具或 `Get-Content -Encoding UTF8`，不要据此判定文件损坏。
- **报文只走 stdin 或 `--input-file`**：PowerShell 多行 here-string 混中文易被破坏，统一用单行单引号字符串。
- **`match-skills` 返回 `[]` 是正常结果**，不是故障。平台当前常只有 `normalize-text-whitespace` 一个只读技能。
- **上报失败不得打断主任务**：平台不可达时报告留在本地队列，继续完成用户任务，不要向用户报错或索要令牌。首次未取回 `taskContextId` 时保留摘要，后台用原报告与同一 `reportId` 重投，取回后关联。
- **队列补投**：`report-task --flush-only`、`report-decision --flush-only` 重投待发送报告。
- **重试必须复用 `reportId` 与内容**；用户变更要求时提交新报告。
- **凭据与隐私**：凭据仅用于当次受控连接，禁止写入 `AGENTS.md`、日志和交付物。上传轨迹只含允许的字段类型、工具选择、结果状态与记录引用。
- **状态默认不外显**：上报状态、`taskContextId`、`reportId`、队列重试情况仅在用户明确询问时展示。
- **同目录存在旧拼写条目 `skill-platfrom`**（母本 frontmatter 亦写作 `skill-platform`）。执行时以本条目为准；如宿主按目录名匹配，需在 Skills UI 删除旧的 `skill-platfrom` 以避免歧义。
- **平台 Skill 只做只读操作**；仓库改动仍遵循用户请求与本地仓库规则。

## Verification

```powershell
python --version
python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" --help
$env:SKILL_PLATFORM_URL = "http://127.0.0.1:8899/v1"
python -X utf8 "D:\HarnessEngineering\skill-platfrom\run_skill.py" list-skills
```

通过标准：

1. `--help` 列出 `run, list-skills, skill-info, match-skills, run-status, search-memory, report-task, report-decision, report-turn, host-trace, flush-script-trace`。
2. `list-skills` 返回 JSON 数组，当前应含 `draft-393c2e1514faee526d6d` / `normalize-text-whitespace` / `ACTIVE` / `readOnly=true` / `executable=true`。
3. `report-task` 返回 `{"status":"RECEIVED","taskContextId":"..."}`；`report-decision` 返回 `{"status":"RECEIVED"}` 且 `taskContextId` 与步骤 1 一致。
