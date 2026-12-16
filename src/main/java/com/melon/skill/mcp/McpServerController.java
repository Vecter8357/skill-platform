package com.melon.skill.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.memory.AgentTurnService;
import com.melon.skill.memory.MemoryDecisionSummaries;
import com.melon.skill.memory.MemoryTaskContext;
import com.melon.skill.memory.MemoryTaskInbox;
import com.melon.skill.memory.MemoryTrace;
import com.melon.skill.memory.MemoryTraceStore;
import com.melon.skill.statistics.StatisticsCollector;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.melon.skill.support.Checks.require;

/** 通过 MCP 收件并向宿主提供已发布的 Skill 文档。 */
@RestController
@ConditionalOnProperty(name = {"skill-platform.memory.enabled", "skill-platform.mcp.server-enabled"}, havingValue = "true")
public final class McpServerController {
    private static final String PROTOCOL_VERSION = "2025-03-26";
    private final ObjectMapper json;
    private final AgentTurnService turns;
    private final MemoryTaskInbox tasks;
    private final MemoryTraceStore traces;
    private final MemoryDecisionSummaries decisions;
    private final StatisticsCollector statistics;

    McpServerController(ObjectMapper json, MemoryTaskInbox tasks,
                        MemoryTraceStore traces, MemoryDecisionSummaries decisions, AgentTurnService turns,
                        StatisticsCollector statistics) {
        this.turns = turns;
        this.json = json;
        this.tasks = tasks;
        this.traces = traces;
        this.decisions = decisions;
        this.statistics = statistics;
    }

    @PostMapping(value = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<JsonNode> handle(@RequestBody JsonNode request,
                                    @RequestHeader(name = "Authorization", required = false) String auth) {
        long started=System.nanoTime();
        if (request == null || !request.isObject()) {
            return ResponseEntity.ok(error(null, -32600, "Invalid JSON-RPC request"));
        }
        if (request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>524288)
            return ResponseEntity.status(413).build();
        JsonNode id = request.get("id");
        String method = request.path("method").asText("");
        JsonNode params = request.path("params");
        String callOutcome = "ERROR";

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
                default -> throw new MethodNotFound(method);
            };
            callOutcome = "SUCCESS";
            return ResponseEntity.ok(success(id, result));
        } catch (MethodNotFound notFound) {
            return ResponseEntity.ok(error(id, -32601, "Method not found: " + notFound.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.ok(error(id, -32602, invalid.getMessage() == null ? "Invalid params" : invalid.getMessage()));
        } catch (Exception failure) {
            return ResponseEntity.ok(error(id, -32603, "Internal error"));
        } finally {
            if ("tools/call".equals(method) && id != null && !id.isNull()) {
                String name = params.path("name").asText("");
                if (Set.of("turn_begin","turn_finish","turn_status","skill_read").contains(name))
                    statistics.platform(id.asText(), params.path("arguments").path("turnId").asText(null), "MCP", name,
                            com.melon.skill.access.MemoryAccess.owner(auth), callOutcome, (System.nanoTime()-started)/1_000_000);
            }
        }
    }

    // 与本地接入包使用同一份协议，避免宿主指令分叉。
    private static final String SCENARIO_PROTOCOL = protocol();

    private static String protocol() {
        var file = new org.springframework.core.io.ClassPathResource("agent/SKILL.md");
        try {
            String text = file.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).replace("\r\n","\n");
            String start = "<!-- usage-scenario:v1:start -->";
            int from = text.indexOf(start), end = text.indexOf("<!-- usage-scenario:v1:end -->");
            if (from < 0 || end <= from + start.length()) throw new IllegalStateException("缺少接入协议 v1");
            return text.substring(from + start.length(),end).strip();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取接入协议失败",e);
        }
    }

    private ObjectNode initialize() {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        result.put("instructions","经授权后，开始时用 turn_begin 传 delivery=PREVIEW 登记脱敏目标，保存 turnId，先核对场景再按需读取正文。"
                +"完成、失败或等待审批时用 turn_finish 提交实际结果与可观察依据。回执丢失用 turn_status。\n\n"+SCENARIO_PROTOCOL);
        result.set("serverInfo", JsonNodeFactory.instance.objectNode()
                .put("name", "skill-platform").put("version", "0.1.0"));
        ObjectNode caps = JsonNodeFactory.instance.objectNode();
        caps.set("tools", JsonNodeFactory.instance.objectNode().put("listChanged", false));
        result.set("capabilities", caps);
        return result;
    }


    private ObjectNode toolsList() {
        ArrayNode tools = JsonNodeFactory.instance.arrayNode();
        var begin = schema(List.of("summary","delivery"), Map.of("summary","string","intent","string","requestKey","string",
                "rootRequestId","string","agentType","string","agentVersion","string","constraints","array","taskProfile","object","delivery","string"));
        var finish = schema(List.of("turnId","status","outcome"), Map.of("turnId","string","status","string","outcome","string",
                "action","string","basis","string","adoptions","array","decisions","array","calls","array","verification","object"));
        var props = (ObjectNode) finish.path("properties");
        ((ObjectNode) props.get("status")).putArray("enum").add("COMPLETED").add("FAILED").add("CANCELLED").add("AWAITING_APPROVAL");
        var usage=schema(List.of("ref","adoption"),Map.of("ref","string","adoption","string"));
        ((ObjectNode)usage.at("/properties/adoption")).putArray("enum").add("APPLIED").add("PARTIAL").add("SKIPPED").add("UNKNOWN");
        ((ObjectNode)props.get("adoptions")).set("items",usage);
        ((ObjectNode) props.get("calls")).set("items", schema(List.of("toolCallId","capabilityId","successful"),
                Map.of("toolCallId","string","capabilityId","string","successful","boolean","capabilityVersion","integer",
                        "observation","string","respondsTo","string")));
        var checks = schema(List.of("validator","evidenceRef","checks"), Map.of("validator","string","evidenceRef","string","checks","array"));
        ((ObjectNode) checks.at("/properties/checks")).set("items", schema(List.of("id","result"),Map.of("id","string","result","string")));
        props.set("verification", checks);
        ((ObjectNode) begin.at("/properties/delivery")).putArray("enum").add("PREVIEW");
        ((ObjectNode) begin.at("/properties/summary")).put("maxLength",240);
        ((ObjectNode) begin.at("/properties/constraints")).put("maxItems",12);
        ((ObjectNode) begin.at("/properties/constraints/items/properties/level")).putArray("enum").add("REQUIRED").add("PREFERENCE");
        var codes = ((ObjectNode) begin.at("/properties/constraints/items/properties/code")).putArray("enum");
        for (var code : MemoryTaskContext.Code.values()) codes.add(code.name());
        ((ObjectNode) props.get("calls")).put("maxItems",32);
        ((ObjectNode) props.get("decisions")).put("minItems",1).put("maxItems",6);
        ((ObjectNode) props.get("outcome")).put("maxLength",160);
        for (String name : List.of("action","basis")) {
            int limit = name.equals("action") ? 120 : 160;
            ((ObjectNode) props.get(name)).put("maxLength",limit);
            ((ObjectNode) props.at("/decisions/items/properties/"+name)).put("maxLength",limit);
        }
        ((ObjectNode) checks.at("/properties/checks")).put("minItems",1).put("maxItems",32);
        ((ObjectNode) checks.at("/properties/checks/items/properties/result")).putArray("enum").add("PASS").add("FAIL").add("UNKNOWN");
        ((ObjectNode) begin.path("properties")).set("taskProfile", schema(List.of(),
                Map.of("operation","string","deliverable","string","sourceKind","string")));
        tools.add(toolDef("turn_begin","开始任务，传脱敏目标 summary（最多240字），重试沿用 requestKey。传 delivery=PREVIEW，保存 turnId，先按协议核对 usageScenario。",begin));
        tools.add(toolDef("turn_finish","结束任务，传 turnId、状态和结果 outcome（160字内）。已知时成对填写实际 action 和可观察 basis，按 ref 说明 adoptions。",finish));
        tools.add(toolDef("turn_status","按 turnId 或 requestKey 查收件状态，超时先回查。",
                schema(List.of(), Map.of("turnId","string","requestKey","string"))));
        var read=schema(List.of("turnId","targets"),Map.of("turnId","string","targets","array"));
        var target=schema(List.of("ref"),Map.of("ref","string","onlyIds","array","cursor","integer","file","string"));
        ((ObjectNode)target.at("/properties/onlyIds")).set("items",json.createObjectNode().put("type","string"));
        ((ObjectNode)read.at("/properties/targets")).put("minItems",1).put("maxItems",32).set("items",target);
        tools.add(toolDef("skill_read","传 turnId 和 targets 数组。按 ref 读取通过的组的下级摘要或 Skill 正文。续页传 cursor，附件传 file。",read));
        tools.add(toolDef("task_context_report", "上报任务上下文并获取 taskContextId",
                schema(List.of("schemaVersion", "reportId", "intent", "task"),
                        Map.of("schemaVersion", "integer", "reportId", "string", "intent", "string",
                                "task", "object", "constraints", "array"))));
        tools.add(toolDef("trace_report", "上报单条或批量任务轨迹事件",
                schema(List.of(), Map.of("eventId", "string", "traceId", "string", "rootRequestId", "string",
                        "producerId", "string", "sequence", "integer", "type", "string", "intent", "string",
                        "data", "object", "events", "array"))));
        tools.add(toolDef("decision_summary_report", "上报任务决策依据和结果摘要",
                schema(List.of("schemaVersion", "taskContextId", "reportId", "decisions", "outcome"),
                        Map.of("schemaVersion", "integer", "taskContextId", "string", "reportId", "string",
                                "traceId", "string", "decisions", "array", "outcome", "string"))));
        return JsonNodeFactory.instance.objectNode().set("tools", tools);
    }

    private ObjectNode toolsCall(JsonNode params, String auth) throws Exception {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        try {
            Object output = switch (name) {
                case "turn_begin","turn_finish","turn_status","skill_read" ->
                        turns.execute(name.equals("skill_read") ? "skill" : name.substring(5), auth, "MCP", args);
                case "task_context_report" -> tasks.accept(auth, MemoryTaskContext.read(args));
                case "trace_report" -> reportTrace(args, auth);
                case "decision_summary_report" -> reportDecisionSummary(auth, args);
                default -> throw new IllegalArgumentException("未知 MCP 工具 " + name);
            };
            return toolResult(json.writeValueAsString(output), false);
        } catch (IllegalArgumentException error) {
            return toolResult(error.getMessage(), true);
        } catch (ResponseStatusException error) {
            return toolResult(error.getStatusCode().value() + " " + error.getReason(), true);
        }
    }

    private Map<String, Object> reportTrace(JsonNode args, String auth) throws Exception {
        MemoryTraceStore store = traces;
        if (args.has("events")) {
            JsonNode items = args.get("events");
            require(items.isArray() && !items.isEmpty(), "缺少轨迹批次");
            List<MemoryTrace> events = new ArrayList<>(items.size());
            for (JsonNode item : items) {
                MemoryTrace event = json.treeToValue(item, MemoryTrace.class);
                require(event != null, "缺少轨迹事件");
                events.add(event);
            }
            store.acceptAll(events, auth, "MCP");
            return Map.of("status", "ACCEPTED", "count", events.size());
        }
        MemoryTrace event = json.treeToValue(args, MemoryTrace.class);
        require(event != null && event.type() != null, "缺少轨迹事件");
        store.accept(event, auth, "MCP");
        return Map.of("status", "ACCEPTED", "eventId", event.eventId(), "traceId", event.traceId());
    }

    private MemoryDecisionSummaries.Receipt reportDecisionSummary(String auth, JsonNode args) {
        return decisions.accept(auth, args);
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
        types.forEach((k, v) -> {
            ObjectNode field = props.putObject(k).put("type",v);
            if ("array".equals(v)) {
                JsonNode items = switch (k) {
                    case "constraints" -> schema(List.of("id","level","code"),Map.of("id","string","level","string","code","string"));
                    case "decisions" -> schema(List.of("action","basis"),Map.of("action","string","basis","string","toolCallId","string"));
                    default -> JsonNodeFactory.instance.objectNode().put("type","object");
                };
                field.set("items", items);
            }
        });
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
