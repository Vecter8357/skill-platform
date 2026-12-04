# Skill Platform

[简体中文](./README.md) | **English**

***We joke that this project is about distilling models and humans. The real goal is to make clueless models a little smarter.***

Skill Platform automatically learns from successful tasks that pass business validation. It analyzes execution traces offline to extract how models choose tools, supply arguments, order actions, and validate results. External agents can retrieve and reuse practices that pass replay validation and human review. The platform also supports publishing, matching, and running reusable Skills.

An external agent that supports Skills and can run Python can connect to the platform to submit traces and retrieve published practices.

```mermaid
flowchart TD
    A["Collect traces from successful tasks that pass business validation"] --> B["Validate traces and extract practices offline"]
    B --> C["Generate a candidate memory"]
    C --> D{"Replay validation on held-out cases"}
    D -->|Pass| E{"Administrator review"}
    D -->|Fail| F["Keep candidate for reassessment"]
    E -->|Approve| G["Publish to Skill Memory"]
    E -->|Return for revision| F
    G --> H["External agents retrieve and reuse practices by task"]
```

## Project structure

| Location | Responsibility |
| --- | --- |
| `com.melon.skill.SkillApplication` | Spring Boot entry point, configuration scanning, and scheduling |
| `com.melon.skill.workflow` | Skill APIs, DAG validation, learning from completion events, version registry, matching, execution, capability connectors, and signed packages |
| `com.melon.skill.memory` | Trace ingestion and correlation, sample validation, model-based summarization, held-out replay, review, publication, and retrieval |
| `com.melon.skill.access` | Skill Memory role checks, external API access, and run ownership |
| `com.melon.skill.config` | Platform, batch processing, and model configuration bindings |
| `com.melon.skill.storage`, `support` | H2 storage and transactions, shared validation, and digests |
| `src/main/resources/static` | Admin console |
| `src/main/外置angent-skill配置` | External Agent Skill instructions, Python client, and host callback protocol |
| `src/test` | Java regression tests and end-to-end tests for the external Python client |

## Getting started

Use Java 21 and Maven. The default file-based H2 database and export signing keys are stored in the project's `data/` directory.

```powershell
mvn clean package
java -jar target/skill-platform-0.1.0-SNAPSHOT.jar
```

Open the admin console. The API lives under `/v1`. Use `GET /v1/skills` to check connectivity because the prefix itself has no route. For LAN deployments, set `SKILL_BIND_ADDRESS` to the server's network interface address and set `SKILL_PORT` as needed. Clients use the address they can reach. [Admin console](http://127.0.0.1:8096/)

Skill Memory is off by default. With Skill Memory off, the bind address and network configuration control access. Once enabled, the API checks role tokens. External clients can submit published read-only Skills, and access to run results is scoped to the submitting token. Internal traces and review endpoints require an admin token. Deploy each service as a single instance with its own database.

| Setting | Purpose |
| --- | --- |
| `SKILL_BIND_ADDRESS`, `SKILL_PORT` | Default to `127.0.0.1` and `8096` |
| `SKILL_DB_URL` | H2 JDBC URL. Integration tests use an independent in-memory database |
| `OPENMANUS_SKILL_CONNECTOR` | OpenManus Connector URL, defaulting to `http://127.0.0.1:8898/api/skill-connector`. Built-in `text.normalize` and `text.length` capabilities run independently |
| `skill-platform.connectors.<prefix>` | Fixed Connector URLs for other integrations. For example, the `docs` prefix routes `docs.read` |
| `SKILL_EMBEDDING_URL`, `SKILL_EMBEDDING_MODEL`, `GJLD_EMBEDDING` | Optional semantic embeddings. Set the full embedding endpoint URL. Requests carry only normalized intent identifiers. With embeddings unavailable, exact intents can still qualify for automatic matching, and approximate text yields suggestions |
| `skill-platform.trusted-keys.[<keyId>]` | Trusted publisher key for cross-instance imports. Retrieve it from the source instance with `GET /v1/signing-key` |

## Learning and running Skills

Integrations send structured completion events to `POST /v1/events/run-completed`. Use a stable `eventId` and a globally unique `rootRequestId`, and reuse both IDs on delivery retries. Repeated runs are grouped by their normalized workflow fingerprint. The third independent successful run creates a candidate. To request a draft explicitly, send the `eventId` to `POST /v1/skills/drafts`. If the completion event has yet to arrive, the service returns `202`, registers the request, and fills the draft after a successful event arrives.

```json
{
  "eventId": "example:run-1",
  "rootRequestId": "example:request-1",
  "origin": "DAG",
  "status": "COMPLETED",
  "finishReason": "END_REACHED",
  "outputValidated": true,
  "intent": "normalize-text-whitespace",
  "allowedCapabilities": ["text.normalize"],
  "inputSchema": {"type":"object","properties":{"text":{"type":"string"}},"required":["text"]},
  "outputSchema": {"type":"object","properties":{"text":{"type":"string"}},"required":["text"]},
  "workflow": {
    "nodes":[{"id":"normalize","kind":"CAPABILITY","target":"text.normalize","version":1,"effect":"READ_ONLY","after":[],"bindings":{"text":"input.text"}}],
    "output":{"text":"nodes.normalize.text"}
  },
  "receipts":[{"nodeId":"normalize","successful":true}]
}
```

A successful Agent event uses `FINAL_ANSWER` as its `finishReason`. The platform runs `text.normalize` and `text.length` locally. Completion events carry field structures and parameter mappings. Keep actual inputs, secrets, authentication headers, web content, and file paths in the originating runtime. The platform supports object schemas, basic field types, `input.<field>`, `nodes.<node>.<field>`, and references to boolean conditions. It checks capability versions and effects before calling an external Connector.

| Action | API |
| --- | --- |
| List Skills and inspect versions | `GET /v1/skills`, `GET /v1/skills/{id}/versions/{version}` |
| Publish, disable, or create a version | `POST /publish`, `POST /disable`, or `POST /revise` on the version URL |
| Configure automatic execution | `PUT /automatic` on the version URL with `{"enabled":true}` |
| Match a Skill | `POST /v1/skills/match` with `intent` and `input` |
| Run a Skill and read results | `POST /v1/skill-runs` with `id`, `version`, `requestId`, and `input`. For automatic execution, also send `automatic:true` and `intent`. Poll `GET /v1/skill-runs/{id}` |
| Approve execution | `POST /v1/skill-runs/{id}/approvals` with the pending approval's `digest` and `confirmed` |
| Disable a capability | `PUT /v1/capabilities/{id}/state` with `{"enabled":false}` |

A Connector implements `GET /capabilities/{id}` and returns `id`, `version`, `effect`, `enabled`, `inputSchema`, and `outputSchema`. Its `POST /capabilities/{id}/invoke` endpoint accepts `version`, `effect`, `input`, `idempotencyKey`, and `approved`, and returns the declared output object. Connectors with side effects should deduplicate requests by idempotency key and keep references that let operators look up external actions.

DAG execution pins published versions, limits nesting to three levels, and rechecks the dependency chain and current capability state. Nodes with side effects pause for approval tied to the specific node and its actual arguments. Queued runs and runs awaiting approval remain available after a restart. Runs interrupted during execution are marked as failed for manual inspection so that actions with unknown outcomes are not dispatched again.

## External Agent integration

Copy the entire external Skill folder into a directory the host scans for Skills. Set the absolute path to the script in `SKILL.md` for the host machine and configure `SKILL_PLATFORM_URL` and the appropriate role tokens. The client uses the Python 3.9+ standard library. [External Skill folder](src/main/外置angent-skill配置/)

This example assumes the platform has one published Skill for `normalize-text-whitespace`.

```powershell
$script = (Resolve-Path -LiteralPath 'src/main/外置angent-skill配置/run_skill.py').Path
$env:SKILL_PLATFORM_URL = 'http://127.0.0.1:8096/v1'
$versions = @(python $script list-skills --intent normalize-text-whitespace | ConvertFrom-Json)
if ($versions.Count -ne 1) { throw 'Select the published version to run first' }
$skill = $versions[0].definition
'{"text":"  hello    skill platform  "}' | python $script run $skill.id $skill.version
```

Use `skill-info` to inspect a version's contract, `match-skills` to find candidates for a task input, and `run-status` to look up a run with its original execution token. When a match has the `AUTO` decision, add `--automatic --intent <intent>` to `run`. If a request times out, look up the existing `runId` or retry with the original request ID and arguments. The result includes the actual `status`, `runId`, and `output`.

With Skill Memory enabled, use the task context protocol to prepare `task-context.json`. Submit a sanitized description and the user's constraints using the script token. Pass the returned `taskContextId` to the host so it can bind the current run in `TASK_STARTED` and submit observed events through `host-trace` or the trace API. [Task context protocol (Chinese)](src/main/外置angent-skill配置/references/task-context.md) · [Host trace guide (Chinese)](src/main/外置angent-skill配置/references/host-trace.md)

```powershell
python $script report-task --input-file ./task-context.json
python $script search-memory normalize-text-whitespace --capability text.normalize 1 --require-constraint COLLAPSE_LINE_BREAKS
```

Pass `--require-constraint <CODE>` for each mandatory requirement. Results include only published memories that have been verified against those constraints and still have valid evidence. With Qdrant enabled, add `--query 'Collapse line breaks and repeated whitespace into a single space'` to search by task description.

After each reported task, the external agent uses `report-decision` to submit actions taken, observable evidence behind those actions, and the outcome. The summary links to the task context and host trace for administrator review. [Decision summary protocol (Chinese)](src/main/外置angent-skill配置/references/task-context.md#决策摘要)

## ZIP migration

Download `skill.zip` for a published version from the console or through `GET /v1/skills/{id}/versions/{version}/export`. The package contains `SKILL.md`, the full DAG, input and output schemas, trigger definitions, policies, pinned capability dependencies, required child Skill definitions, and an Ed25519 signature. Runtime snapshots, credentials, and historical data stay on the source instance.

Add the source instance's public key to the destination's trusted keys. Import from the console or upload a multipart `file` to `POST /v1/skill-imports`. Imported versions start as drafts. Publish required child Skills before publishing the root Skill. The destination uses its own Connector bindings and configures execution and automatic triggering locally.

## Skill Memory

Skill Memory ingests traces, validates and summarizes them offline, runs held-out replays, and exposes approved practices for retrieval. The platform stores pending traces, candidates, and released versions separately. External queries return only published versions backed by valid evidence.

Set `SKILL_MEMORY_ENABLED=true` and configure `SKILL_MEMORY_HOST_TOKEN`, `SKILL_MEMORY_SCRIPT_TOKEN`, `SKILL_MEMORY_READER_TOKEN`, and `SKILL_MEMORY_ADMIN_TOKEN` according to their roles. The operations guide covers the model connection, evidence revocation, and replay APIs. [Skill Memory operations guide (Chinese)](docs/skill-memory-operations.md)

Set `SKILL_MEMORY_VECTOR_STORE_PROVIDER=qdrant` to reuse an existing Qdrant instance with a separate index for published memories. External agents can use `search-memory --query` to search by task description. Skill Platform checks each match against the release status, evidence, and capability versions in H2 before returning it. [Similarity search configuration (Chinese)](docs/skill-memory-operations.md#按任务描述检索)

## Regression tests

```powershell
mvn package
python src/test/python/skill_memory_e2e.py target/skill-platform-0.1.0-SNAPSHOT.jar
```

The Python test starts a temporary instance and verifies version discovery, automatic matching and execution, run lookup, trace submission, offline processing, replay review, retrieval, and revocation. Use `--task-context` to test task reporting and constraint filtering, and `--qdrant` to test vector retrieval. Use `--live-model` to run against the configured model or `--host <local LAN IPv4>` to use a LAN interface.

## LangChain4j-Springboot integration tests

Build this project first. From the root of LangChain4j-Springboot, run the following command with the path to your local Skill Platform JAR.

```powershell
mvn -pl openmanus-app -am '-Dtest=SkillPlatformEndToEndTest,SkillTaskValidatorsTest,DefaultAgentRuntimeTest,DagWorkflowServiceTest,SharedReActRegressionTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dskill.platform.jar=D:/Code/Java/skill-platform/target/skill-platform-0.1.0-SNAPSHOT.jar' test
```

The test starts a separate Skill Platform process and exercises the Agent Runtime, DAG engine, completion-event queue, and Connector over HTTP. It uses test doubles for model decisions and the DAG run repository. It also verifies that OpenManus can call a published read-only version as a `SKILL` capability.

## Disclaimer and non-commercial use

The project is independently maintained by its maintainers and hosted on GitHub. The project is provided as is. To the extent permitted by applicable law, the maintainers make no warranties about its functionality, accuracy, availability, or fitness for a particular purpose, and are not liable for losses arising from the use, deployment, or inability to use the project.

This project is for personal learning, research, and non-commercial evaluation only. **Commercial use is prohibited**, including commercial deployment, paid services, resale, and integration into commercial products or services.

Viewing and forking public repositories are subject to GitHub's platform terms. [GitHub repository licensing guidance](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/licensing-a-repository)
