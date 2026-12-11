# 在当前电脑自动拉取并安装 Skill Platform

请按以下顺序自动完成从远程仓库稀疏拉取、部署安装、配置常驻规则与安装后验证。执行过程中若遇到命令或环境报错，请先定位原因并修复后继续，每一步完成后给出简要验证结果。

## 1. 使用 Git 稀疏检出拉取源目录
在临时工作目录中执行 Git 稀疏检出，仅拉取 `src/main/外置angent-skill配置` 目录（路径包含中文与空格，请务必保留双引号）：

```bash
git clone --filter=blob:none --no-checkout [https://github.com/Vecter8357/skill-platform.git](https://github.com/Vecter8357/skill-platform.git) skill-platform-sparse
cd skill-platform-sparse
git sparse-checkout init --cone
git sparse-checkout set "src/main/外置angent-skill配置"
git checkout main