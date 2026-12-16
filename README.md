# Skill Platform
[V1 可选场景组](docs/skill-scenario-groups.md) · [一句话安装](docs/InstallationPrompt.md) · [Git 导入及场景配置](docs/git-import-check/implementation.md) · [原方案与验收用例](docs/git-import-check/README.md)

***本项目奔着蒸馏模型加蒸馏人类的方向去的（笑话），实际只是为了如何让智障模型稍微聪明点的方向***
- Skill Platform 从通过业务校验的成功任务中自动学习经验，离线归纳模型如何选择工具、传入参数、安排执行顺序和验证结果。经验经回放验证与人工审核后发布，外部 Agent 可按任务检索并复用。平台也支持发布、匹配和执行可复用的 Skill。
  通过给外部任意Agent增加指定skill和Python脚本，即可远程总结学习归纳方法论
-接收 Agent 的任务描述、运行轨迹、决策依据和结果摘要。大模型按实际任务类型归纳可复用的 Skill Markdown，管理员确认发布后，Agent 可通过 HTTP 或 MCP 读取并在宿主中使用。

[从任务轨迹到可复用 Skill](docs/skill-reuse.md)介绍现有流程、样本分析和改进顺序。[跨 Agent 试用记录](docs/skill-reuse-evaluation.md)包含两份候选 Skill、模拟任务和评分表。

第一阶段已实现 [P0-A、P0-B 和 P1](docs/stage-one.md)。四份改造设计依次覆盖 [P0 采集与验收](docs/skill-reuse-p0.md)、[P1 规则归纳](docs/skill-reuse-p1.md)、[P2 检索与使用](docs/skill-reuse-p2.md)、[P3 评估与回滚](docs/skill-reuse-p3.md)。P2 和 P3 留待试点数据分析。

[两条独立接入路径](docs/agent-channels.md)区分现有实测能力和改造目标。[宿主兼容与验收](docs/agent-hosts.md)列出 TRAE、WorkBuddy、dsh、Pi、Claude 和 Cursor 的上报条件。

## 一句话安装接入 Skill

把下面这句话发给要接入平台的 Agent。

```text
请在 GitHub 仓库 Vecter8357/skill-platform（main）中查找并读取 agent_install_skill.md，按说明为当前 Agent 安装、配置并验证接入 Skill。如果已经存在该skill，请更新最新的技能。
```

如果 Agent 无法搜索仓库，可用[带文件直链的提示词](docs/InstallationPrompt.md#通过直链安装)。

## 启动

需要 Java 21 和 Maven。使用管理台 Git 导入还需在服务端安装 Git。运行 `mvn package` 后，`target/` 下会生成可执行 JAR 和独立的 `config/application.yml`。JAR 内不含 YAML。配置模板位于 [src/main/config/application.yml](src/main/config/application.yml)。

首次部署时，把 JAR 和 `config/application.yml` 一起复制到服务目录。按服务器环境修改该文件，再从服务目录启动。升级时只替换 JAR，保留服务器上的 `config/` 和 `data/`。

```shell
java -jar skill-platform-0.1.0-SNAPSHOT.jar --spring.config.location=file:./config/application.yml
```

显式指定配置文件可在缺失时阻止启动。服务由其他目录启动时可使用 `--spring.config.location=file:/etc/skill-platform/application.yml`。默认 H2 数据路径相对于进程工作目录，迁移时请保持工作目录不变或用 `SKILL_DB_URL` 指向原数据库。修改配置后重启服务。

Linux 服务器也可使用 [start.sh](deploy/start.sh) 和 [stop.sh](deploy/stop.sh)。将两个脚本复制到服务目录，执行 `chmod 750 start.sh stop.sh`，将 JAR 命名为 `skill-platform.jar`。用 `./start.sh` 启动，用 `./stop.sh` 正常关闭。脚本以所在目录为工作目录，读取 `config/application.yml`，追加日志到 `app.log`，用 `.skill-platform.pid` 记录进程。升级时先确认关闭成功，再替换 JAR 并启动。

本地开发时，若项目根目录没有 `config/application.yml`，先从模板复制一份。该本机文件已被 Git 忽略。在项目根目录执行 `java -jar target/skill-platform-0.1.0-SNAPSHOT.jar`，管理台默认位于 `http://127.0.0.1:8899/`。

启动前设置 `SKILL_MEMORY_ADMIN_TOKEN` 供管理台使用。服务器开放远程访问前配置 `SKILL_AGENT_TOKENS`（逗号分隔，留空时允许匿名接入），每个客户端只持其中一个。用 `SKILL_BIND_ADDRESS` 和 `SKILL_PORT` 指定监听地址与端口。模型读取 `ZHIPU_BASE_URL`、`ZHIPU_MODEL_NAME` 和 `ZHIPU_API_KEY`，接口为兼容 Chat Completions 的服务。本地存储默认位于 `data/skill-platform.mv.db`。

## 使用

1. 在管理台「从 Git 导入」填写仓库、分支与可选子目录。勾选入口，核对使用场景和附件后保存为草稿。
2. 平台定时归纳。管理员也可在「Skill 版本」点击「归纳待处理上报」。
3. 在「Skill 版本」单独审核或勾选多份草稿，表头可全选待审核稿。点击「批量发布」后填写一次审核人，并核对各稿的附件、动作及回退依据。也可点击「批量驳回」填写统一原因。每份独立提交，失败或跳过且仍待审核的草稿会保留勾选。
4. 独立 Skill 直接发布。在「场景管理」创建可选的多级目录，添加已审核的成员，试算、审核并发布。服务端与接入包需一起更新，所有成员读取均使用 v1 的 items 和 targets。
5. Agent 通过 Python `begin-turn` 或 MCP `turn_begin` 传 `"delivery":"PREVIEW"`。先按统一协议在本地核对摘要，符合场景才读取正文。最后用 `finish-turn` 或 `turn_finish` 提交实际结果。

[接口与部署配置](docs/skill-memory-operations.md) · [宿主接入 Skill](src/main/外置angent-skill配置/SKILL.md)
