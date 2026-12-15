# 可选场景组 V1 验收记录

2026-12-15 · [协议与需求](skill-scenario-groups.md) · [统一接入说明](../src/main/外置angent-skill配置/SKILL.md)

## 累计检查

| 阶段 | 已完成的检查 | 本轮结果 |
|---|---|---|
| P0 | 盘点现有单候选、历史直读和版本状态。冻结独立读取两次与工程目录按需展开的约定 | 原有 15 项集成测试和管理台交互通过 |
| P1 | 重跑 P0。新建、嵌套、复制、移动、批量引用、移出、循环与空组拦截、审核键校验 | 16 项集成测试通过。已区分编组勾选与审核勾选，DOM 用例通过 |
| P2 | 重跑前序功能，旧接口断言改成拒绝访问。根与成员分页、混合读取、按路径限定、同版本去重、跨轮和身份隔离、停用与撤销 | 21 项集成测试通过。为保证三种通道同测，客户端字段和 MCP Schema 在本阶段同步 |
| P3 | 重跑 P0–P2。新 Git 草稿待入组、无效组回滚、审核前不可见、单独发布后仍不可见、目录发布后可见、试算和统计 | 22 项集成测试通过，管理台与在线仓库通过 |
| P4 | 重跑 P0–P3。接入包解压、Python 帮助、同源 MCP 初始化说明、工具字段、逐成员采用统计 | 22 项集成测试通过。旧匹配、资源和无 PREVIEW 请求均已拒绝 |
| P5 | 重跑前述范围，增加跨成员附件隔离、位置收紧、未读采用拦截、两种宿主的分组决策与浏览器流程 | 25 项集成测试，失败、错误和跳过均为 0。浏览器与独立宿主用例见下文 |

使用 [anbeime/skill 的 main 提交](https://github.com/anbeime/skill/commit/73de604999a6123bd2cb3c1598273e09b06b3203) 扫描到 137 个入口。管理页默认创建 121 份隔离草稿、选中 793 份附件，最大单项 279 份。另有 16 项需要人工处理。固定快照、并发重试、失败保留、私仓授权和撤销也在累计检查范围内。

## 实际宿主与浏览器

Pi 1.10.0 和 Claude Code 2.1.346 作为受测客户端，在临时目录关闭工具、加载同一份 v1 规则，分别对合成候选做选择。测试程序将各自的决定通过 Python 接入包或 MCP 提交给隔离服务。每种宿主 12 个独立用例均为 4 个读取、8 个跳过，各读 4 次首页和 4 次续页。另有 8 个单节点判断，覆盖非目标项目、大小写、仅指定 ID 豁免、单纯提及、独立文档、禁用、父组允许但子组拒绝、成员通过。两个宿主各自实际读取 4 份正文，误读和漏选均为 0。

这些结果验证显式加载规则后的合成判断与真实传输。触发、接口调用和记录由测试程序驱动，不代表所有宿主自动触发率、实际业务采用率或后续模型的一致性。未批量更新员工电脑。

[Chromium 浏览器验收](git-import-check/scene_browser.py) 运行已打包 JAR 和真实脚本，在内存库测试两层建组、Git 新增指定成员、审核、生效前隔离、发布、场景试算和分层正文。检查 320、390、768、1280 像素视口。首轮发现 Windows Java 启动器会残留子进程，改为使用 JAVA_HOME 的 Java 后完整复验并退出。

## 复验

PowerShell 7，JDK 21，Maven，Python，Node.js。设置 NODE_PATH 使 jsdom 可用。浏览器用例依赖 Python Playwright 和 Chromium。工作目录为项目根。隔离数据库使用随机测试令牌。

```powershell
./docs/git-import-check/regress.ps1 -Through P3
python -X utf8 docs/git-import-check/scene_browser.py
```

上面的 P3 是原 Git 回归脚本的最高档位，已覆盖所有场景组测试类。普通运行使用固定决策回放，不自动请求外部模型。需要重新进行独立客户端试验时，在授权的测试机上使用两个终端。首个终端运行 `./docs/git-import-check/regress.ps1 -Through P3 -InteractivePilot`，等待本轮生成 `target/pilot/tasks.json` 后，在另一个终端运行 `python -X utf8 docs/git-import-check/host_choices.py pi claude`。随后运行 `./docs/git-import-check/regress.ps1 -Through P3 -HostPilot` 验证分组选择。请对照运行时间及 `target/pilot` 下的 interactive 和 observed 报告，区分测试决策与回放。
