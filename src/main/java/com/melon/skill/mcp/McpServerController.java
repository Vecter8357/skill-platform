package com.melon.skill.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.access.MemoryAccess;
import com.melon.skill.memory.MemoryDecisionSummaries;
import com.melon.skill.memory.MemoryPublished;
import com.melon.skill.memory.MemoryRecords.CapabilityRef;
import com.melon.skill.memory.MemorySimilaritySearch;
import com.melon.skill.memory.MemoryTaskContext;
import com.melon.skill.memory.MemoryTaskInbox;
import com.melon.skill.memory.MemoryTrace;
import com.melon.skill.memory.MemoryTraceStore;
import com.melon.skill.workflow.SkillMatcher;
import com.melon.skill.workflow.SkillModels;
import com.melon.skill.workflow.SkillRegistry;
import com.melon.skill.workflow.SkillRuns;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.melon.skill.support.Checks.require;

/** Streamable HTTP MCP Server：对外暴露 Skill 匹配/执行、Memory 检索与只读 Skill 工具。 */
/**
 * MCP 服务端控制器，将 JSON-RPC 方法映射到 Skill、Memory 和能力相关服务。
 */
@RestController
@ConditionalOnProperty(prefix = "skill-platform.mcp", name = "server-enabled", havingValue = "true", matchIfMissing = true)
public final class McpServerController {
    private static final String PROTOCOL_VERSION = "2025-03-26";

    private final ObjectMapper json;
    private final SkillRegistry registry;
    private final SkillMatcher matcher;
    private final SkillRuns runs;
    private final McpCapabilityClient mcpClient;
    private final ObjectProvider<MemoryAccess> memoryAccess;
    private final ObjectProvider<MemoryPublished> memoryPublished;
    private final ObjectProvider<MemorySimilaritySearch> memorySimilarity;
    private final ObjectProvider<MemoryTaskInbox> memoryTaskInbox;
    private final ObjectProvider<MemoryTraceStore> memoryTraceStore;
    private final ObjectProvider<MemoryDecisionSummaries> memoryDecisionSummaries;

    McpServerController(ObjectMapper json, SkillRegistry registry, SkillMatcher matcher, SkillRuns runs,
                        McpCapabilityClient mcpClient, ObjectProvider<MemoryAccess> memoryAccess,
                        ObjectProvider<MemoryPublished> memoryPublished,
                        ObjectProvider<MemorySimilaritySearch> memorySimilarity,
                        ObjectProvider<MemoryTaskInbox> memoryTaskInbox,
                        ObjectProvider<MemoryTraceStore> memoryTraceStore,
                        ObjectProvider<MemoryDecisionSummaries> memoryDecisionSummaries) {
        this.json = json;
        this.registry = registry;
        this.matcher = matcher;
        this.runs = runs;
        this.mcpClient = mcpClient;
        this.memoryAccess = memoryAccess;
        this.memoryPublished = memoryPublished;
        this.memorySimilarity = memorySimilarity;
        this.memoryTaskInbox = memoryTaskInbox;
        this.memoryTraceStore = memoryTraceStore;
        this.memoryDecisionSummaries = memoryDecisionSummaries;
    }

    @PostMapping(value = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<JsonNode> handle(@RequestBody JsonNode request,
                                    @RequestHeader(name = "Authorization", required = false) String auth) {
        if (request == null || !request.isObject()) {
            return ResponseEntity.ok(error(null, -32600, "Invalid JSON-RPC request"));
        }
        JsonNode id = request.get("id");
        String method = request.path("method").asText("");
        JsonNode params = request.path("params");

        // JSON-RPC Notification（无 id）返回 202 Accepted
        if (id == null || id.isNull()) {
            return ResponseEntity.accepted().build();
        }
        try {
            JsonNode result = switch (method) {
                case "initialize" -> initialize();
                case "ping" -> JsonNodeFactory.instance.objectNode();
                case "tools/list" -> toolsList();
                case "tools/call" -> toolsCall(params, auth);
                case "resources/list" -> resourcesList();
                case "resources/read" -> resourcesRead(params);
                default -> throw new MethodNotFound(method);
            };
            return ResponseEntity.ok(success(id, result));
        } catch (MethodNotFound notFound) {
            return ResponseEntity.ok(error(id, -32601, "Method not found: " + notFound.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.ok(error(id, -32602, invalid.getMessage() == null ? "Invalid params" : invalid.getMessage()));
        } catch (Exception failure) {
            return ResponseEntity.ok(error(id, -32603, "Internal error: " + failure.getMessage()));
        }
    }

    @PostMapping("/v1/mcp/clients/{alias}/refresh")
    ResponseEntity<Void> refreshClient(@PathVariable String alias) {
        mcpClient.refresh(alias);
        return ResponseEntity.noContent().build();
    }

    private ObjectNode initialize() {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        result.set("serverInfo", JsonNodeFactory.instance.objectNode()
                .put("name", "skill-platform").put("version", "0.1.0"));
        ObjectNode caps = JsonNodeFactory.instance.objectNode();
        caps.set("tools", JsonNodeFactory.instance.objectNode().put("listChanged", false));
        caps.set("resources", JsonNodeFactory.instance.objectNode().put("subscribe", false).put("listChanged", false));
        result.set("capabilities", caps);
        return result;
    }

    private ObjectNode toolsList() {
        ArrayNode tools = JsonNodeFactory.instance.arrayNode();
        tools.add(toolDef("skill_match", "根据意图与输入参数匹配已发布的 Skill",
                schema(List.of("intent", "input"), Map.of("intent", "string", "input", "object"))));
        tools.add(toolDef("skill_run", "执行已发布的只读 Skill，快速任务会同步等待结果",
                schema(List.of("id", "version", "input"), Map.of(
                        "id", "string", "version", "integer", "requestId", "string",
                        "input", "object", "automatic", "boolean", "intent", "string"))));
        tools.add(toolDef("skill_run_status", "查询 Skill 执行状态与输出",
                schema(List.of("runId"), Map.of("runId", "string"))));
        if (memoryPublished.getIfAvailable() != null) {
            tools.add(toolDef("memory_search", "按意图或任务描述检索已发布的 Skill Memory 经验",
                    schema(List.of(), Map.of("intent", "string", "query", "string", "requiredConstraints", "array",
                            "taskContextId", "string", "allowedCapabilities", "array"))));
        }
        if (memoryTaskInbox.getIfAvailable() != null) {
            tools.add(toolDef("task_context_report", "上报脱敏任务上下文并获取 taskContextId",
                    schema(List.of("schemaVersion", "reportId", "intent", "task", "constraints"),
                            Map.of("schemaVersion", "integer", "reportId", "string", "intent", "string",
                                    "task", "object", "constraints", "array"))));
        }
        if (memoryTraceStore.getIfAvailable() != null) {
            tools.add(toolDef("trace_report", "上报单条或批量脱敏任务轨迹事件",
                    schema(List.of(), Map.of("eventId", "string", "traceId", "string", "rootRequestId", "string",
                            "producerId", "string", "sequence", "integer", "type", "string", "intent", "string",
                            "data", "object", "events", "array"))));
        }
        if (memoryDecisionSummaries.getIfAvailable() != null) {
            tools.add(toolDef("decision_summary_report", "上报任务决策摘要并关联 taskContextId",
                    schema(List.of("schemaVersion", "taskContextId", "reportId", "traceId", "decisions", "outcome"),
                            Map.of("schemaVersion", "integer", "taskContextId", "string", "reportId", "string",
                                    "traceId", "string", "decisions", "array", "outcome", "string"))));
        }
        // 将已发布的活跃只读 Skill 直接映射为原生 MCP Tool（skill.<id>）
        for (SkillModels.Version version : registry.activeLatestVersions()) {
            SkillModels.SkillView view = registry.view(version);
            if (view.executable() && view.readOnly()) {
                SkillModels.Definition def = version.definition();
                tools.add(toolDef("skill." + def.id(), "执行只读 Skill: " + def.intent() + " (v" + def.version() + ")",
                        def.inputSchema()));
            }
        }
        return JsonNodeFactory.instance.objectNode().set("tools", tools);
    }

    private ObjectNode toolsCall(JsonNode params, String auth) {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        require(!name.isBlank(), "缺少工具名称");
        if (!args.isObject()) args = JsonNodeFactory.instance.objectNode();
        String owner = owner(auth);
        try {
            Object output = switch (name) {
                case "skill_match" -> matcher.match(args.path("intent").asText(""), args.path("input"));
                case "skill_run" -> runSkill(
                        args.path("id").asText(""),
                        args.path("version").asInt(0),
                        args.path("requestId").asText("mcp-" + UUID.randomUUID()),
                        args.path("intent").asText(null),
                        args.path("input"),
                        args.path("automatic").asBoolean(false),
                        owner);
                case "skill_run_status" -> {
                    var run = runs.get(args.path("runId").asText(""));
                    if (owner != null && !owner.equals(run.owner)) {
                        throw new IllegalArgumentException("无权访问该执行记录");
                    }
                    yield SkillModels.RunView.of(run);
                }
                case "memory_search" -> searchMemory(args, auth);
                case "task_context_report" -> reportTaskContext(auth, args);
                case "trace_report" -> reportTrace(args);
                case "decision_summary_report" -> reportDecisionSummary(auth, args);
                default -> {
                    if (name.startsWith("skill.")) {
                        String skillId = name.substring("skill.".length());
                        SkillModels.Version target = registry.activeLatestVersions().stream()
                                .filter(v -> v.definition().id().equals(skillId))
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException("Skill 不存在或未启用: " + skillId));
                        yield runSkill(skillId, target.definition().version(), "mcp-" + UUID.randomUUID(),
                                null, args, false, owner);
                    }
                    throw new IllegalArgumentException("未知 MCP 工具: " + name);
                }
            };
            return toolResult(json.writeValueAsString(output), false);
        } catch (IllegalArgumentException businessError) {
            return toolResult(businessError.getMessage(), true);
        } catch (ResponseStatusException statusError) {
            return toolResult(statusError.getReason() != null ? statusError.getReason() : statusError.getMessage(), true);
        } catch (Exception unexpected) {
            return toolResult("工具执行异常: " + unexpected.getMessage(), true);
        }
    }

    private SkillModels.RunView runSkill(String id, int version, String requestId, String intent,
                                         JsonNode input, boolean automatic, String owner) {
        var req = new SkillModels.ExecutionRequest(id, version, requestId, intent, input, automatic);
        SkillModels.RunView view = runs.enqueue(req, owner);
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline
                && (view.status() == SkillModels.RunStatus.QUEUED || view.status() == SkillModels.RunStatus.RUNNING)) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            view = SkillModels.RunView.of(runs.get(view.id()));
        }
        return view;
    }

    private Object searchMemory(JsonNode args, String auth) {
        MemoryPublished published = memoryPublished.getIfAvailable();
        MemorySimilaritySearch similarity = memorySimilarity.getIfAvailable();
        require(published != null, "Skill Memory 未启用");
        String intent = args.path("intent").asText("");
        String query = args.path("query").asText("");
        var constraints = new HashSet<MemoryTaskContext.Code>();
        if (args.path("requiredConstraints").isArray()) {
            args.path("requiredConstraints").forEach(item ->
                    constraints.add(MemoryTaskContext.Code.valueOf(item.asText())));
        }
        var allowed = new HashSet<CapabilityRef>();
        if (args.has("allowedCapabilities")) {
            require(args.path("allowedCapabilities").isArray(), "可用能力需要数组");
            args.path("allowedCapabilities").forEach(item -> allowed.add(json.convertValue(item, CapabilityRef.class)));
        }
        String taskContextId = args.path("taskContextId").textValue();
        var required = args.has("requiredConstraints") ? constraints : null;
        if (!query.isBlank() && similarity != null) {
            return similarity.search(new MemorySimilaritySearch.Request(
                    query, intent.isBlank() ? null : intent, null, allowed, 5, required, taskContextId), auth);
        }
        require(!intent.isBlank(), "memory_search 需要提供 intent 或 query");
        return published.search(new MemoryPublished.Search(intent, null, allowed, required, taskContextId), auth);
    }

    private MemoryTaskInbox.Receipt reportTaskContext(String auth, JsonNode args) {
        MemoryTaskInbox inbox = memoryTaskInbox.getIfAvailable();
        require(inbox != null, "Skill Memory 未启用");
        return inbox.accept(auth, MemoryTaskContext.read(args));
    }

    private Map<String, Object> reportTrace(JsonNode args) throws Exception {
        MemoryTraceStore store = memoryTraceStore.getIfAvailable();
        require(store != null, "Skill Memory 未启用");
        if (args.has("events")) {
            JsonNode items = args.get("events");
            require(items.isArray() && !items.isEmpty(), "缺少轨迹批次");
            List<MemoryTrace> events = new ArrayList<>(items.size());
            for (JsonNode item : items) {
                MemoryTrace event = json.treeToValue(item, MemoryTrace.class);
                require(event != null, "缺少轨迹事件");
                events.add(event);
            }
            store.acceptAll(events);
            return Map.of("status", "ACCEPTED", "count", events.size());
        }
        MemoryTrace event = json.treeToValue(args, MemoryTrace.class);
        require(event != null && event.type() != null, "缺少轨迹事件");
        store.accept(event, MemoryAccess.roleFor(event.type()));
        return Map.of("status", "ACCEPTED", "eventId", event.eventId(), "traceId", event.traceId());
    }

    private MemoryDecisionSummaries.Receipt reportDecisionSummary(String auth, JsonNode args) {
        MemoryDecisionSummaries summaries = memoryDecisionSummaries.getIfAvailable();
        require(summaries != null, "Skill Memory 未启用");
        return summaries.accept(auth, args);
    }

    private ObjectNode resourcesList() {
        ArrayNode resources = JsonNodeFactory.instance.arrayNode();
        for (SkillModels.Version version : registry.activeLatestVersions()) {
            SkillModels.Definition def = version.definition();
            ObjectNode item = JsonNodeFactory.instance.objectNode();
            item.put("uri", "skill://" + def.id() + "/versions/" + def.version());
            item.put("name", def.id() + " v" + def.version());
            item.put("description", "Intent: " + def.intent());
            item.put("mimeType", "application/json");
            resources.add(item);
        }
        return JsonNodeFactory.instance.objectNode().set("resources", resources);
    }

    private ObjectNode resourcesRead(JsonNode params) throws Exception {
        String uri = params.path("uri").asText("");
        require(uri.startsWith("skill://"), "不支持的资源 URI: " + uri);
        String rest = uri.substring("skill://".length());
        String[] parts = rest.split("/");
        require(parts.length == 3 && "versions".equals(parts[1]), "无效的 Skill 资源 URI");
        int ver = Integer.parseInt(parts[2]);
        SkillModels.Definition def = registry.activeDefinition(new SkillModels.Ref(parts[0], ver));
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", uri);
        content.put("mimeType", "application/json");
        content.put("text", json.writeValueAsString(def));
        return JsonNodeFactory.instance.objectNode().set("contents", JsonNodeFactory.instance.arrayNode().add(content));
    }

    private String owner(String auth) {
        MemoryAccess access = memoryAccess.getIfAvailable();
        if (access == null || access.admin(auth)) return null;
        return MemoryAccess.owner(auth);
    }

    private static ObjectNode toolDef(String name, String description, JsonNode inputSchema) {
        ObjectNode tool = JsonNodeFactory.instance.objectNode();
        tool.put("name", name);
        tool.put("description", description);
        tool.set("inputSchema", inputSchema);
        return tool;
    }

    private static ObjectNode toolResult(String text, boolean isError) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.put("type", "text");
        item.put("text", text == null ? "" : text);
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.set("content", JsonNodeFactory.instance.arrayNode().add(item));
        result.put("isError", isError);
        return result;
    }

    private static ObjectNode schema(List<String> required, java.util.Map<String, String> types) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("type", "object");
        ObjectNode props = JsonNodeFactory.instance.objectNode();
        types.forEach((k, v) -> props.set(k, JsonNodeFactory.instance.objectNode().put("type", v)));
        root.set("properties", props);
        ArrayNode req = JsonNodeFactory.instance.arrayNode();
        required.forEach(req::add);
        root.set("required", req);
        return root;
    }

    private static ObjectNode success(JsonNode id, JsonNode result) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("jsonrpc", "2.0");
        node.set("id", id);
        node.set("result", result);
        return node;
    }

    private static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("jsonrpc", "2.0");
        node.set("id", id == null ? JsonNodeFactory.instance.nullNode() : id);
        node.set("error", JsonNodeFactory.instance.objectNode().put("code", code).put("message", message));
        return node;
    }

    private static final class MethodNotFound extends RuntimeException {
        MethodNotFound(String method) { super(method); }
    }
}
