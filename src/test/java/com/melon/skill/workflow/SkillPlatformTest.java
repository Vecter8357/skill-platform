package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melon.skill.SkillApplication;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static com.melon.skill.workflow.SkillGraph.objectSchema;
import static com.melon.skill.workflow.SkillModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:skill-platform-test")
class SkillPlatformTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode TEXT = objectSchema(Map.of("text", "string"));
    private static final AtomicInteger WRITES = new AtomicInteger();
    private static final HttpServer CONNECTOR = connector();

    @Autowired SkillLearning learning;
    @Autowired SkillRegistry registry;
    @Autowired SkillMatcher matcher;
    @Autowired SkillRuns runs;
    @Autowired SkillPackages packages;
    @Autowired SkillCapabilities capabilities;

    @DynamicPropertySource
    static void connectorProperty(DynamicPropertyRegistry registry) {
        registry.add("skill-platform.connectors.fixture", () -> "http://127.0.0.1:" + CONNECTOR.getAddress().getPort());
        registry.add("skill-platform.embedding-url", () -> "http://127.0.0.1:" + CONNECTOR.getAddress().getPort() + "/embed");
        registry.add("skill-platform.embedding-model", () -> "fixture-embedding");
    }

    @AfterAll
    static void closeConnector() { CONNECTOR.stop(0); }

    @Test
    void learnsOnlyAfterThreeDistinctSuccessfulRunsAndExportsTheFullDefinition() throws Exception {
        String intent = "normalize-sample";
        Node step = node("text.normalize", Effect.READ_ONLY, "step");
        var first = event("normal-1", "request-1", intent, step);
        var repeat = event("normal-2", "request-1", intent, step);
        assertThat(learning.requestDraft("normal-1").state()).isEqualTo("PENDING");
        learning.accept(first);
        learning.accept(first);
        learning.accept(repeat);
        learning.accept(event("normal-3", "request-2", intent, step));
        awaitState("normal-3", "LEARNED");
        assertThat(registry.versions()).noneMatch(version ->
                version.status() == Status.CANDIDATE && version.definition().intent().equals(intent));

        var excluded = new CompletionEvent("normal-excluded", "request-3", "AGENT", "COMPLETED", "MAX_TOOL_CALLS",
                true, intent, Set.of(), null, null, null, null);
        assertThat(learning.accept(excluded).state()).isEqualTo("IGNORED");
        learning.accept(event("normal-4", "request-3", intent, step));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(registry.versions())
                .filteredOn(version -> version.status() == Status.CANDIDATE && version.definition().intent().equals(intent)).hasSize(1));
        Version candidate = registry.versions().stream().filter(version -> version.status() == Status.CANDIDATE
                && version.definition().intent().equals(intent)).findFirst().orElseThrow();
        Ref ref = ref(candidate.definition());
        assertThat(candidate.status()).isEqualTo(Status.CANDIDATE);
        assertThat(learning.requestDraft("normal-1").skill().status()).isEqualTo(Status.DRAFT);
        assertThat(registry.publish(ref).executable()).isTrue();
        registry.setAuto(ref, true);
        assertThat(matcher.match(intent, input("  one   two ")).getFirst().decision()).isEqualTo("AUTO");
        assertThat(matcher.match("cleanup-sample", input(" one two ")).getFirst().decision()).isEqualTo("AUTO");

        var request = new ExecutionRequest(ref.id(), ref.version(), "normalize-run", intent, input("  one   two "), true);
        RunView start = runs.enqueue(request);
        assertThat(runs.enqueue(request).id()).isEqualTo(start.id());
        assertThat(terminal(start.id(), RunStatus.COMPLETED).output.path("text").asText()).isEqualTo("one two");

        byte[] zip = packages.export(ref);
        assertThat(names(zip)).anyMatch(name -> name.endsWith("/SKILL.md"))
                .anyMatch(name -> name.endsWith("/assets/workflow.json"))
                .anyMatch(name -> name.endsWith("/assets/dependencies.lock.json"));
        assertThat(packages.importZip(zip).created()).isZero();
        assertThatThrownBy(() -> packages.importZip(tamper(zip))).hasMessageContaining("摘要");

        var key = packages.publicKey();
        try (var target = new SpringApplicationBuilder(SkillApplication.class).web(WebApplicationType.NONE).run(
                "--spring.datasource.url=jdbc:h2:mem:skill-package-target",
                "--skill-platform.trusted-keys.[" + key.keyId() + "]=" + key.publicKey())) {
            SkillPackages importer = target.getBean(SkillPackages.class);
            SkillRegistry destination = target.getBean(SkillRegistry.class);
            assertThat(importer.importZip(zip).created()).isEqualTo(1);
            assertThat(destination.get(ref).status()).isEqualTo(Status.DRAFT);
            destination.publish(ref);
            SkillRuns targetRuns = target.getBean(SkillRuns.class);
            RunView replay = targetRuns.enqueue(new ExecutionRequest(ref.id(), 1, "imported-run", null, input("  portable  test "), false));
            await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> assertThat(targetRuns.get(replay.id()).status).isEqualTo(RunStatus.COMPLETED));
            assertThat(targetRuns.get(replay.id()).output.path("text").asText()).isEqualTo("portable test");
        }

        capabilities.setEnabled("text.normalize", false);
        try {
            assertThat(registry.view(registry.get(ref)).executable()).isFalse();
            assertThat(matcher.match(intent, input("test"))).isEmpty();
        } finally {
            capabilities.setEnabled("text.normalize", true);
        }
    }

    @Test
    void gatesWritesAndPausesAutomaticRunsAfterTwoFailures() {
        Ref write = draft("write-sample", "fixture.writer", Effect.WRITE);
        registry.publish(write);
        assertThatThrownBy(() -> registry.setAuto(write, true)).hasMessageContaining("只读");
        RunView run = runs.enqueue(new ExecutionRequest(write.id(), 1, "write-1", null, input("approved text"), false));
        Run waiting = terminal(run.id(), RunStatus.AWAITING_APPROVAL);
        assertThat(WRITES).hasValue(0);
        assertThatThrownBy(() -> runs.approve(run.id(), "incorrect", true)).hasMessageContaining("审批内容");
        String digest = waiting.approval.digest();
        runs.approve(run.id(), digest, true);
        assertThat(terminal(run.id(), RunStatus.COMPLETED).output.path("text").asText()).isEqualTo("approved text");
        assertThat(WRITES).hasValue(1);
        assertThatThrownBy(() -> runs.approve(run.id(), digest, true)).hasMessageContaining("没有待审批");

        Ref flaky = draft("flaky-sample", "fixture.flaky", Effect.READ_ONLY);
        registry.publish(flaky);
        registry.setAuto(flaky, true);
        for (int index = 1; index <= 2; index++) {
            var attempt = runs.enqueue(new ExecutionRequest(flaky.id(), 1, "flaky-" + index, "flaky-sample", input("value"), true));
            terminal(attempt.id(), RunStatus.FAILED);
        }
        assertThat(registry.get(flaky).automaticFailures()).isEqualTo(2);
        assertThat(registry.get(flaky).autoEnabled()).isFalse();
        assertThat(matcher.match("flaky-sample", input("value")).getFirst().decision()).isEqualTo("SUGGEST");
        registry.setAuto(flaky, true);
        assertThat(registry.get(flaky).automaticFailures()).isZero();
    }

    @Test
    void packagesNestedDefinitionsAndRejectsCyclesAndUnsafeFields() throws Exception {
        Ref child = draft("child-sample", "text.length", Effect.READ_ONLY);
        registry.publish(child);
        Definition start = registry.get(child).definition();
        JsonNode length = objectSchema(Map.of("length", "integer"));
        Node childNode = new Node("child", Kind.SKILL, child.id(), 1, Effect.READ_ONLY, List.of(), Map.of("text", "input.text"), null);
        var parent = new Definition("parent-sample", 1, "parent-sample", TEXT, length,
                new Workflow(List.of(childNode), Map.of("length", "nodes.child.length")));
        registry.save(parent, Status.DRAFT);
        Ref ref = ref(parent);
        registry.publish(ref);
        assertThat(names(packages.export(ref))).anyMatch(name -> name.contains("/assets/subflows/"));
        RunView run = runs.enqueue(new ExecutionRequest(ref.id(), 1, "nested-run", null, input("四😀"), false));
        assertThat(terminal(run.id(), RunStatus.COMPLETED).output.path("length").asInt()).isEqualTo(2);
        var cyclicNode = new Node("child", Kind.SKILL, child.id(), 1, Effect.READ_ONLY, List.of(), Map.of("text", "input.text"), null);
        var cyclic = new Definition(child.id(), 2, start.intent(), TEXT, length,
                new Workflow(List.of(cyclicNode), Map.of("length", "nodes.child.length")));
        assertThatThrownBy(() -> registry.revise(child, cyclic)).hasMessageContaining("循环");
        assertThatThrownBy(() -> SkillGraph.schema(objectSchema(Map.of("filePath", "string"))))
                .hasMessageContaining("字段");
    }

    private Ref draft(String intent, String capability, Effect effect) {
        String id = "draft-event-" + intent;
        learning.accept(event(id, "request-" + intent, intent, node(capability, effect, "step")));
        return ref(learning.requestDraft(id).skill().definition());
    }

    private static Node node(String capability, Effect effect, String id) {
        return new Node(id, Kind.CAPABILITY, capability, 1, effect, List.of(), Map.of("text", "input.text"), null);
    }

    private static CompletionEvent event(String eventId, String root, String intent, Node node) {
        boolean length = "text.length".equals(node.target());
        String field = length ? "length" : "text";
        return new CompletionEvent(eventId, root, "AGENT", "COMPLETED", "FINAL_ANSWER", true, intent, Set.of(node.target()),
                TEXT, length ? objectSchema(Map.of(field, "integer")) : TEXT,
                new Workflow(List.of(node), Map.of(field, "nodes." + node.id() + "." + field)),
                List.of(new Receipt(node.id(), true)));
    }

    private static Ref ref(Definition definition) { return new Ref(definition.id(), definition.version()); }
    private static JsonNode input(String text) { return JSON.createObjectNode().put("text", text); }

    private void awaitState(String id, String expected) {
        await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> assertThat(learning.event(id).state()).isEqualTo(expected));
    }

    private Run terminal(String id, RunStatus expected) {
        await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> assertThat(runs.get(id).status).isEqualTo(expected));
        return runs.get(id);
    }

    private static List<String> names(byte[] zip) throws Exception {
        List<String> names = new ArrayList<>();
        try (var in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) names.add(entry.getName());
        }
        return names;
    }

    private static byte[] tamper(byte[] zip) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var in = new ZipInputStream(new ByteArrayInputStream(zip)); var out = new ZipOutputStream(buffer)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                out.putNextEntry(new ZipEntry(entry.getName()));
                byte[] body = in.readAllBytes();
                if (entry.getName().endsWith("SKILL.md")) body[0] = '!';
                out.write(body);
                out.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    private static HttpServer connector() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/embed", request -> {
                String intent = JSON.readTree(request.getRequestBody()).path("input").asText();
                boolean knownIntent = Set.of("normalize-sample", "cleanup-sample").contains(intent);
                byte[] body = JSON.writeValueAsBytes(Map.of("data", List.of(Map.of("embedding", List.of(1, 0)))));
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(knownIntent ? 200 : 404, body.length);
                try (var out = request.getResponseBody()) { out.write(body); }
            });
            server.createContext("/capabilities/", request -> {
                String path = request.getRequestURI().getPath();
                String id = path.split("/")[2];
                var effect = id.endsWith("writer") ? Effect.WRITE : Effect.READ_ONLY;
                byte[] body;
                int status = 200;
                if ("GET".equals(request.getRequestMethod())) {
                    body = JSON.writeValueAsBytes(new Capability(id, 1, effect, true, TEXT, TEXT));
                } else {
                    Invocation invocation = JSON.readValue(request.getRequestBody(), Invocation.class);
                    if (!invocation.approved() || effect != Effect.WRITE) {
                        body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        status = 422;
                    } else {
                        WRITES.incrementAndGet();
                        body = JSON.writeValueAsBytes(invocation.input());
                    }
                }
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(status, body.length);
                try (var out = request.getResponseBody()) { out.write(body); }
            });
            server.start();
            return server;
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }
}
