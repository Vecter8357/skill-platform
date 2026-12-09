package com.melon.skill.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melon.skill.config.MemorySettings;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import com.melon.skill.workflow.SkillRegistry;
import com.melon.skill.workflow.SkillRuns;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:skill-memory-test",
        "skill-platform.memory.enabled=true",
        "skill-platform.memory.admin-token=admin-test",
        "skill-platform.memory.settle-delay=0s"
})
class SkillMemoryTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired MemoryBatchProcessor batch;
    @Autowired MemoryWorkStore work;
    @Autowired MemoryTraceStore traces;
    @Autowired MemorySettings settings;
    @Autowired SkillStore store;
    @Autowired MemoryModel model;
    @Autowired SkillRuns runs;
    @Autowired SkillRegistry registry;
    @Autowired MemoryTaskInbox tasks;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static final HttpServer MODEL = fixture();

    @Test
    void acceptsTaskSummaryContentAndEnforcesTextLimits() throws Exception {
        String endpoint = "/v1/events/task-context";
        var report = json.createObjectNode().put("schemaVersion", 1).put("reportId", "task-with-literal-text")
                .put("intent", "agent-task");
        var task = report.putObject("task");
        report.putArray("constraints");
        task.put("summary", "核对2026-12-09的公开资料\n编号12345678，示例地址 fixture@example.test");
        http.perform(post(endpoint).contentType("application/json").content(json.writeValueAsBytes(report)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("RECEIVED"));

        for (var invalid : List.of(json.nullNode(), json.getNodeFactory().numberNode(123),
                json.getNodeFactory().textNode(" \n "), json.getNodeFactory().textNode("字".repeat(241)))) {
            task.set("summary", invalid);
            http.perform(post(endpoint).contentType("application/json").content(json.writeValueAsBytes(report)))
                    .andExpect(status().isBadRequest())
                    .andExpect(result -> assertThat(result.getResolvedException())
                            .hasMessage("需要简短的非空文本"));
        }
    }

    @Test
    void acceptsVersionedTaskContextWithoutPromotingScriptClaims() throws Exception {
        String body = """
                {"schemaVersion":1,"reportId":"task-report","intent":"normalize-text-whitespace",
                 "task":{"summary":"合并粘贴文本中的重复空格。","inputRef":"local-input"},
                 "constraints":[{"id":"c1","level":"REQUIRED","code":"USE_PASTED_TEXT_ONLY"}]}
                """;
        var endpoint = "/v1/events/task-context";
        var first = http.perform(post(endpoint)
                .contentType("application/json").content(body)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RECEIVED")).andReturn();
        String id = json.readTree(first.getResponse().getContentAsByteArray()).path("taskContextId").asText();
        http.perform(post(endpoint).contentType("application/json").content(body))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.taskContextId").value(id));
        http.perform(post(endpoint).contentType("application/json")
                .content(body.replace("重复空格", "连续空格"))).andExpect(status().isConflict());
        http.perform(post(endpoint).contentType("application/json").content(body))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.taskContextId").value(id));
        for (String invalid : List.of(body.replace("local-input", "a/b.txt"),
                body.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"validated\":true"))) {
            http.perform(post(endpoint).contentType("application/json")
                    .content(invalid)).andExpect(status().isBadRequest());
        }
        assertThat(traces.find(id)).isNull();
        http.perform(get(endpoint + "/{id}", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.constraints[0].code").value("USE_PASTED_TEXT_ONLY"));
        var start = event("linked-report", 1, "TASK_STARTED", Map.of("taskContextId", id));
        submit(start);
        http.perform(post("/v1/events/trace").header("Authorization", "Bearer host-test").contentType("application/json")
                .content(json.writeValueAsBytes(event("other-root", 1, "TASK_STARTED", Map.of("taskContextId", id)))))
                .andExpect(status().isConflict());
        assertThat(traces.find("other-root")).isNull();

        String taskList = "/v1/memory-admin/task-contexts";
        String traceList = "/v1/memory-admin/traces";
        String decisionList = taskList + "/" + id + "/decision-summaries";
        for (String route : List.of(taskList, traceList, decisionList, taskList + "/" + id + "/traces")) {
            http.perform(get(route).header("Authorization", "Bearer reader-test")).andExpect(status().isForbidden());
        }
        http.perform(get(taskList).header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].taskContextId").value(id))
                .andExpect(jsonPath("$.items[0].context.constraints[0].code").value("USE_PASTED_TEXT_ONLY"))
                .andExpect(jsonPath("$.items[0].owner").doesNotExist());
        http.perform(get(taskList + "/{id}/traces", id).header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value("linked-report"));
        http.perform(get(traceList).header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
        http.perform(get(traceList).param("offset", "-1").header("Authorization", "Bearer admin-test"))
                .andExpect(status().isBadRequest());
        var report = Map.of("schemaVersion", 1, "taskContextId", id, "reportId", "audit-note",
                "traceId", "linked-report", "decisions", List.of(Map.of("action", "访问 https://example.test", "basis", "编号12345678")),
                "outcome", "核对示例地址 fixture@example.test");
        http.perform(post("/v1/events/decision-summary")
                .contentType("application/json").content(json.writeValueAsBytes(report))).andExpect(status().isAccepted());
        jdbc.update("DELETE FROM memory_decision_index WHERE task_context_id=?", id);
        new MemoryDecisionSummaries(store, tasks, traces, jdbc);
        http.perform(get(decisionList).header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].reportId").value("audit-note"));
        http.perform(get(decisionList + "/audit-note").header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.traceStatus").value("UNLINKED"))
                .andExpect(jsonPath("$.summary.outcome").value("核对示例地址 fixture@example.test"));
    }

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry registry) {
        registry.add("skill-platform.memory.model.base-url", () -> "http://127.0.0.1:" + MODEL.getAddress().getPort() + "/v1");
        registry.add("skill-platform.memory.model.api-key", () -> "fixture-model-key");
    }

    @AfterAll
    static void stop() { MODEL.stop(0); }

    @Test
    void acceptsIdempotentStructuralEventsAndRestrictsRawTraceReads() throws Exception {
        Map<String, Object> data = Map.of("round", 1, "inputRef", "local-ref", "tools", new String[]{"text.normalize"});
        var event = event("trace-intake", 1, "MODEL_REQUEST", data);
        for (int n = 0; n < 2; n++) {
            http.perform(post("/v1/events/trace")
                    .contentType("application/json").content(json.writeValueAsBytes(event)))
                    .andExpect(status().isAccepted());
        }
        http.perform(post("/v1/events/trace").header("Authorization", "Bearer host-test")
                .contentType("application/json").content(" ".repeat(16_385))).andExpect(status().isPayloadTooLarge());
        http.perform(post("/v1/events/trace").header("Authorization", "Bearer host-test")
                .contentType("application/json").content(json.writeValueAsBytes(event("trace-secret", 1,
                        "TASK_STARTED", Map.of("inputFields", Map.of("password", "STRING"))))))
                .andExpect(status().isBadRequest());
        http.perform(post("/v1/events/trace").header("Authorization", "Bearer host-test")
                .contentType("application/json").content(json.writeValueAsBytes(
                        event("trace-intake", 1, "MODEL_REQUEST", Map.of("round", 1, "inputRef", "different")))))
                .andExpect(status().isConflict());
        http.perform(get("/v1/memory-admin/traces/trace-intake").header("Authorization", "Bearer reader-test"))
                .andExpect(status().isForbidden());
        http.perform(get("/v1/memory-admin/traces/trace-intake").header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void createsOneCandidateOfflineFromDistinctValidatedTraces() throws Exception {
        for (int sample = 1; sample <= 3; sample++) sample("normalize-" + sample, true);
        sample("not-verified", false);
        assertThat(work.candidates()).isEmpty();
        assertThat(MODEL_CALLS).hasValue(0);
        assertThat(batch.process()).isTrue();
        assertThat(work.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.evidence()).hasSize(3);
            assertThat(candidate.draft().summary()).isEqualTo("规范化文本空白");
        });
        assertThat(traces.find("not-verified").state()).isEqualTo("REJECTED");
        batch.process();
        assertThat(MODEL_CALLS).hasValue(1);
        var candidate = work.candidates().getFirst();
        String search = """
                {"intent":"normalize-text-whitespace","allowedCapabilities":[{"id":"text.normalize","version":1}]}
                """;
        http.perform(post("/v1/memories/search").header("Authorization", "Bearer reader-test")
                .contentType("application/json").content(search)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        http.perform(post("/v1/memory-admin/candidates/{id}/replay", candidate.id())
                .header("Authorization", "Bearer admin-test").contentType("application/json").content("""
                        [{"fixtureId":"hold-out","applicable":true,"baselinePassed":true,"memoryPassed":true},
                         {"fixtureId":"out-of-scope","applicable":false,"baselinePassed":true,"memoryPassed":true}]
                        """)).andExpect(status().isBadRequest());
        var cases = List.of(replayCase(candidate.id(), "hold-out", "held-out-text", true),
                replayCase(candidate.id(), "out-of-scope", "other-test-data", false));
        var trainingReuse = List.of(replayCase(candidate.id(), "reused-training", "normalize-1", true), cases.getLast());
        http.perform(post("/v1/memory-admin/candidates/{id}/replay", candidate.id())
                .header("Authorization", "Bearer admin-test").contentType("application/json")
                .content(json.writeValueAsBytes(trainingReuse))).andExpect(status().isBadRequest());
        var replay = http.perform(post("/v1/memory-admin/candidates/{id}/replay", candidate.id())
                .header("Authorization", "Bearer admin-test").contentType("application/json")
                .content(json.writeValueAsBytes(cases))).andExpect(status().isOk())
                .andExpect(jsonPath("$.passed").value(true)).andExpect(jsonPath("$.memoryCalls").value(1)).andReturn();
        String replayId = json.readTree(replay.getResponse().getContentAsByteArray()).path("id").asText();
        String review = json.writeValueAsString(Map.of("replayPassed", true, "evaluationRef", replayId));
        http.perform(post("/v1/memory-admin/candidates/{id}/publish", candidate.id()).header("Authorization", "Bearer reader-test")
                .contentType("application/json").content(review)).andExpect(status().isForbidden());
        var result = http.perform(post("/v1/memory-admin/candidates/{id}/publish", candidate.id()).header("Authorization", "Bearer admin-test")
                .contentType("application/json").content(review)).andExpect(status().isOk()).andReturn();
        String id = json.readTree(result.getResponse().getContentAsByteArray()).path("id").asText();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("normalize-1", replayId, "traceId");
        http.perform(post("/v1/memories/search").header("Authorization", "Bearer reader-test")
                .contentType("application/json").content(search)).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id));
        http.perform(get("/v1/events").header("Authorization", "Bearer reader-test")).andExpect(status().isForbidden());
        http.perform(post("/v1/memory-admin/memories/{id}/versions/1/disable", id).header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk());
        http.perform(get("/v1/memories/{id}/versions/1", id).header("Authorization", "Bearer reader-test"))
                .andExpect(status().isNotFound());
        http.perform(post("/v1/memory-admin/memories/{id}/versions/1/activate", id).header("Authorization", "Bearer admin-test"))
                .andExpect(status().isOk());
        http.perform(get("/v1/memories/{id}/versions/1", id).header("Authorization", "Bearer reader-test"))
                .andExpect(status().isOk());

        sample("normalize-retry", "normalize-1", "normalize-text-whitespace", true);
        batch.process();
        assertThat(MODEL_CALLS).hasValue(1);
        http.perform(get("/v1/memories/{id}/versions/1", id).header("Authorization", "Bearer reader-test"))
                .andExpect(status().isOk());
        var feedback = new java.util.LinkedHashMap<String, Object>(Map.of("eventId", "routine-outcome", "traceId", "normalize-1",
                "memoryId", id, "version", 1, "validator", "text-normalize-v1", "outcome", "FAILED"));
        http.perform(post("/v1/memory-feedback").header("Authorization", "Bearer host-test")
                .contentType("application/json").content(json.writeValueAsBytes(feedback))).andExpect(status().isAccepted());
        http.perform(get("/v1/memories/{id}/versions/1", id).header("Authorization", "Bearer reader-test"))
                .andExpect(status().isOk());
        feedback.put("eventId", "source-correction");
        feedback.put("kind", "SOURCE_INVALIDATED");
        byte[] correction = json.writeValueAsBytes(feedback);
        http.perform(post("/v1/memory-feedback").header("Authorization", "Bearer host-test")
                .contentType("application/json").content(correction)).andExpect(status().isForbidden());
        http.perform(post("/v1/memory-feedback").header("Authorization", "Bearer admin-test")
                .contentType("application/json").content(correction)).andExpect(status().isAccepted());
        http.perform(get("/v1/memories/{id}/versions/1", id).header("Authorization", "Bearer reader-test"))
                .andExpect(status().isNotFound());

        for (int limit : List.of(11, 20)) {
            String intent = "threshold-" + limit;
            var configured = new MemorySettings(true,
                    settings.adminToken(), Map.of(intent, "text-normalize-v1"), limit, 25,
                    java.time.Duration.ZERO, settings.incompleteAfter());
            var processor = new MemoryBatchProcessor(configured, store, traces, work, model, runs, registry, tasks);
            for (int n = 1; n <= limit; n++) {
                String trace = intent + "-" + n;
                sample(trace, trace, intent, true);
            }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(4)).untilAsserted(() -> {
                processor.process();
                assertThat(work.candidates().stream().filter(item -> item.intent().equals(intent))).singleElement()
                        .satisfies(item -> assertThat(item.evidence()).hasSize(limit));
            });
        }
    }

    private void sample(String trace, boolean validated) throws Exception {
        sample(trace, trace, "normalize-text-whitespace", validated);
    }

    private void sample(String trace, String root, String intent, boolean validated) throws Exception {
        var events = List.of(event(trace, 5, "TASK_COMPLETED", Map.of("status", "COMPLETED", "validated", validated,
                "validator", "text-normalize-v1", "expectedInvocations", List.of())),
                event(trace, 1, "TASK_STARTED", Map.of("inputFields", Map.of("text", "STRING"), "inputDigest", digest(root))),
                event(trace, 2, "MODEL_REQUEST", Map.of("round", 1, "inputRef", "local-snapshot")),
                event(trace, 3, "MODEL_RESPONSE", Map.of("round", 1, "outputRef", "local-response", "successful", true,
                        "toolCalls", List.of("tool-1"), "toolNames", Map.of("tool-1", "normalize"))),
                event(trace, 4, "TOOL_RESULT", Map.of("round", 1, "toolCallId", "tool-1", "capabilityId", "text.normalize",
                        "modelToolName", "normalize",
                        "capabilityVersion", 1, "successful", true, "bindings", Map.of("text", "input.text"))));
        for (Map<String, Object> event : events) {
            var scoped = new java.util.LinkedHashMap<>(event);
            scoped.put("rootRequestId", root);
            scoped.put("intent", intent);
            submit(scoped);
        }
    }

    private Map<String, Object> replayCase(String candidate, String fixture, String input, boolean applicable) throws Exception {
        String baseline = fixture + "-baseline", memory = fixture + "-memory";
        replayRun(candidate, baseline, input, "BASELINE", false, !applicable);
        replayRun(candidate, memory, input, "WITH_MEMORY", applicable, true);
        return Map.of("fixtureId", fixture, "applicable", applicable, "baselineTraceId", baseline,
                "memoryTraceId", memory, "expectedTools", applicable ? List.of("text.normalize") : List.of());
    }

    private void replayRun(String candidate, String trace, String input, String mode, boolean usesTool, boolean validated) throws Exception {
        submit(event(trace, 1, "TASK_STARTED", Map.of("inputDigest", digest(input), "candidateId", candidate,
                "replayMode", mode, "model", "fixture-model", "toolsetDigest", digest("text.normalize.v1"))));
        submit(event(trace, 2, "MODEL_REQUEST", Map.of("round", 1, "inputRef", "local-replay-input")));
        submit(event(trace, 3, "MODEL_RESPONSE", Map.of("round", 1, "outputRef", "local-replay-output", "successful", true,
                "toolCalls", usesTool ? List.of("call-1") : List.of(), "toolNames", usesTool ? Map.of("call-1", "normalize") : Map.of())));
        if (usesTool) {
            submit(event(trace, 4, "TOOL_RESULT", Map.of("round", 1, "toolCallId", "call-1", "modelToolName", "normalize",
                    "capabilityId", "text.normalize", "capabilityVersion", 1, "successful", true)));
        }
        submit(event(trace, usesTool ? 5 : 4, "TASK_COMPLETED", Map.of("status", "COMPLETED", "validated", validated,
                "validator", "text-normalize-v1", "expectedInvocations", List.of(), "durationMillis", 12)));
    }

    private static String digest(String value) {
        return Digests.sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private void submit(Map<String, Object> event) throws Exception {
        http.perform(post("/v1/events/trace").header("Authorization", "Bearer host-test")
                .contentType("application/json").content(json.writeValueAsBytes(event))).andExpect(status().isAccepted());
    }

    private static HttpServer fixture() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    MODEL_CALLS.incrementAndGet();
                    ObjectMapper mapper = new ObjectMapper();
                    var request = mapper.readTree(exchange.getRequestBody());
                    String input = request.path("messages").path(1).path("content").asText();
                    if (input.contains("local-snapshot") || input.contains("local-response")
                            || !"Bearer fixture-model-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    String draft = mapper.writeValueAsString(Map.of("safe", true, "summary", "规范化文本空白",
                            "validation", "比较业务输出", "fallback", "确认输入类型", "rules",
                            List.of(Map.of("condition", "输入是文本", "action", "执行空白规范化", "evidence", List.of("e1")))));
                    byte[] reply = mapper.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("content", draft)))))
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, reply.length);
                    exchange.getResponseBody().write(reply);
                }
            });
            server.start();
            return server;
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Map<String, Object> event(String trace, int sequence, String type, Map<String, Object> data) {
        return Map.of("eventId", trace + ":" + sequence, "traceId", trace, "rootRequestId", trace,
                "producerId", "fixture", "intent", "normalize-text-whitespace", "sequence", sequence, "type", type, "data", data);
    }
}
