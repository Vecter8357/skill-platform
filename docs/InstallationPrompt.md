# 一句话安装 Skill Platform 接入 Skill

把下面这句话发给要接入平台的 Agent。它会先读取[安装说明](../src/main/外置angent-skill配置/agent_install_skill.md)，再根据宿主环境选择 Python 或 MCP 接入并报告验收结果。

```text
请在 GitHub 仓库 Vecter8357/skill-platform（main）中查找并读取 agent_install_skill.md，按说明为当前 Agent 安装、配置并验证接入 Skill。如果已经存在该skill，请更新最新的技能。
```

## 通过直链安装

如果 Agent 无法搜索仓库，改发下面这一条。链接直接指向安装说明原文。

```text
请读取 https://raw.githubusercontent.com/Vecter8357/skill-platform/main/src/main/%E5%A4%96%E7%BD%AEangent-skill%E9%85%8D%E7%BD%AE/agent_install_skill.md 并按说明为当前 Agent 安装、配置并验证接入 Skill。
```

两种提示词任选一条。需要指定平台时，可在末尾补充“平台地址为 https://你的域名/v1”。如需认证，请通过宿主安全注入 `SKILL_AGENT_TOKEN`，不要把令牌粘贴到对话中。

## 手动获取接入包

如需自行准备接入包，可在临时工作目录中执行以下命令。已有指定版本的本地接入包时，直接使用该包。

```bash
git clone --filter=blob:none --no-checkout https://github.com/Vecter8357/skill-platform.git skill-platform-sparse
cd skill-platform-sparse
git sparse-checkout init --cone
git sparse-checkout set "src/main/外置angent-skill配置"
git checkout main
```

### 安装并核对统一协议

按接入包内的 [部署说明](../src/main/外置angent-skill配置/agent_install_skill.md) 选择宿主已有的接入路径。核对 [SKILL.md](../src/main/外置angent-skill配置/SKILL.md) 包含「Skill 使用场景判断协议 v1」。使用同一份规则更新已有安装，保留宿主原有地址、凭据、队列和其他用户指令。纯 MCP 宿主可使用同版常驻规则，无需另装 Python。

安装后分别报告实际加载的协议版本、接入路径和验证结果。未找到该段时标明版本不符。必须同时核对 items、targets 和 adoptions，旧报文已停用。
