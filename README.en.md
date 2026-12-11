# Skill Platform

The platform receives task descriptions, host traces, decisions and outcome summaries. A language model groups the reports by actual task type and drafts Markdown Skills. An administrator confirms publication. Agents read published Skills through HTTP or MCP and apply them in their host environments.

Build with Java 21 and Maven using `mvn package`, then run `java -jar target/skill-platform-0.1.0-SNAPSHOT.jar`. The default admin UI is at `http://127.0.0.1:8899/`.

[Operations and API](docs/skill-memory-operations.md) · [Host integration](src/main/外置angent-skill配置/SKILL.md)
