# 在当前电脑自动拉取并安装 Skill Platform

请按以下顺序自动完成从远程仓库稀疏拉取、部署安装、配置常驻规则与安装后验证。执行过程中若遇到命令或环境报错，请先定位原因并修复后继续，每一步完成后给出简要验证结果。

## 1. 使用 Git 稀疏检出拉取源目录
在临时工作目录中执行 Git 稀疏检出，仅拉取 `src/main/外置angent-skill配置` 目录。已有指定版本的本地接入包时，直接使用该包。

```bash
git clone --filter=blob:none --no-checkout https://github.com/Vecter8357/skill-platform.git skill-platform-sparse
cd skill-platform-sparse
git sparse-checkout init --cone
git sparse-checkout set "src/main/外置angent-skill配置"
git checkout main
```

## 2. 安装并核对统一协议

按接入包内的 [部署说明](../src/main/外置angent-skill配置/agent_install_skill.md) 选择宿主已有的接入路径。核对 [SKILL.md](../src/main/外置angent-skill配置/SKILL.md) 包含「Skill 使用场景判断协议 v1」。使用同一份规则更新已有安装，保留宿主原有地址、凭据、队列和其他用户指令。纯 MCP 宿主可使用同版常驻规则，无需另装 Python。

安装后分别报告实际加载的协议版本、接入路径和验证结果。未找到该段时标明版本不符。必须同时核对 items、targets 和 adoptions，旧报文已停用。
