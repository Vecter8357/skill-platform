# Skill Platform

The platform receives task descriptions, host traces, decisions and outcome summaries. A language model groups the reports by actual task type and drafts Markdown Skills. An administrator confirms publication. Agents read published Skills through HTTP or MCP and apply them in their host environments.

Build with Java 21 and Maven using `mvn package`. Deploy the JAR and `config/application.yml` from `target/` together. Set `SKILL_MEMORY_ADMIN_TOKEN` and `SKILL_AGENT_TOKENS` on the server. From the deployment directory, run `java -jar skill-platform-0.1.0-SNAPSHOT.jar --spring.config.location=file:./config/application.yml`. The default admin UI is at `http://127.0.0.1:8899/`. Keep the server configuration and data directory when replacing the JAR.

[Operations and API](docs/skill-memory-operations.md) · [Host integration](src/main/外置angent-skill配置/SKILL.md)
