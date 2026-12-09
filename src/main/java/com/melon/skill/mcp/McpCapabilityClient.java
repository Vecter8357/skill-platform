package com.melon.skill.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.config.SkillSettings;
import com.melon.skill.workflow.SkillModels.Capability;
import com.melon.skill.workflow.SkillModels.Effect;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static com.melon.skill.support.Checks.require;

/** 远程 HTTP MCP Client 桥接器：将外部 MCP Server 的 Tools 映射为平台标准 Capability。 */
/**
 * MCP 能力客户端：连接远程 MCP 服务、缓存工具目录并转发能力调用。
 */
@Component
public final class McpCapabilityClient {
    private static final Set<String> SUPPORTED_TYPES = Set.of("string", "integer", "number", "boolean", "object", "array", "null");

    private record RemoteTool(Capability capability, String remoteName) {}
    private record ServerState(String sessionId, Map<String, RemoteTool> tools, long expiresAtMillis) {}

    private final SkillSettings settings;
    private final ObjectMapper json;
    private final ConcurrentHashMap<String, RestClient> httpClients = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ServerState> states = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong(1);

    McpCapabilityClient(SkillSettings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    public boolean handles(String capabilityId) {
        int dot = capabilityId == null ? -1 : capabilityId.indexOf('.');
        if (dot <= 0) return false;
        String alias = capabilityId.substring(0, dot);
        return settings.mcp().clients().containsKey(alias);
    }

    public Capability find(String capabilityId, boolean localEnabled) {
        String alias = aliasOf(capabilityId);
        SkillSettings.McpServerConfig cfg = configOf(alias);
        ServerState state = ensureTools(alias, cfg);
        RemoteTool remote = state.tools().get(capabilityId);
        require(remote != null, "远程 MCP 能力不存在 " + capabilityId);
        Capability base = remote.capability();
        return new Capability(base.id(), base.version(), base.effect(),
                localEnabled && base.enabled(), base.inputSchema(), base.outputSchema());
    }

    public JsonNode invoke(String capabilityId, JsonNode args, String idempotencyKey) {
        String alias = aliasOf(capabilityId);
        SkillSettings.McpServerConfig cfg = configOf(alias);
        ServerState state = ensureTools(alias, cfg);
        RemoteTool remote = state.tools().get(capabilityId);
        require(remote != null, "远程 MCP 能力不存在 " + capabilityId);

        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("name", remote.remoteName());
        params.set("arguments", args == null ? JsonNodeFactory.instance.objectNode() : args);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            params.set("_meta", JsonNodeFactory.instance.objectNode().put("idempotencyKey", idempotencyKey));
        }

        JsonNode result;
        try {
            result = rpc(alias, cfg, state.sessionId(), "tools/call", params);
        } catch (SessionExpired expired) {
            states.remove(alias);
            ServerState refreshed = ensureTools(alias, cfg);
            result = rpc(alias, cfg, refreshed.sessionId(), "tools/call", params);
        }

        if (result.path("isError").asBoolean(false)) {
            throw new IllegalArgumentException("远程 MCP 工具执行失败: " + extractText(result));
        }
        ObjectNode normalized = JsonNodeFactory.instance.objectNode();
        normalized.put("text", extractText(result));
        normalized.set("raw", result);
        return normalized;
    }

    public void refresh(String alias) {
        states.remove(alias);
        SkillSettings.McpServerConfig cfg = configOf(alias);
        ensureTools(alias, cfg);
    }

    private ServerState ensureTools(String alias, SkillSettings.McpServerConfig cfg) {
        long now = System.currentTimeMillis();
        ServerState existing = states.get(alias);
        if (existing != null && existing.expiresAtMillis() > now) {
            return existing;
        }
        synchronized (alias.intern()) {
            existing = states.get(alias);
            if (existing != null && existing.expiresAtMillis() > System.currentTimeMillis()) {
                return existing;
            }
            String sessionId = initialize(alias, cfg);
            JsonNode listResult = rpc(alias, cfg, sessionId, "tools/list", JsonNodeFactory.instance.objectNode());
            Map<String, RemoteTool> mapped = new HashMap<>();
            JsonNode tools = listResult.path("tools");
            if (tools.isArray()) {
                for (JsonNode tool : tools) {
                    String remoteName = tool.path("name").asText("");
                    if (remoteName.isBlank()) continue;
                    String capId = alias + "." + normalizeName(remoteName);
                    Effect effect = resolveEffect(cfg, remoteName);
                    JsonNode inputSchema = normalizeSchema(tool.path("inputSchema"));
                    JsonNode outputSchema = defaultOutputSchema();
                    mapped.put(capId, new RemoteTool(
                            new Capability(capId, 1, effect, true, inputSchema, outputSchema),
                            remoteName));
                }
            }
            ServerState updated = new ServerState(sessionId, Map.copyOf(mapped),
                    System.currentTimeMillis() + cfg.listTtl().toMillis());
            states.put(alias, updated);
            return updated;
        }
    }

    private String initialize(String alias, SkillSettings.McpServerConfig cfg) {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("protocolVersion", "2025-03-26");
        params.set("capabilities", JsonNodeFactory.instance.objectNode());
        params.set("clientInfo", JsonNodeFactory.instance.objectNode()
                .put("name", "skill-platform").put("version", "0.1.0"));

        ObjectNode request = rpcEnvelope("initialize", params, true);
        ResponseEntity<String> response = post(alias, cfg, null, request);
        parseRpcResult(response.getBody());
        String sessionId = response.getHeaders().getFirst("Mcp-Session-Id");
        // 发送 notifications/initialized（通知无 id，不强制要求响应体）
        try {
            post(alias, cfg, sessionId, rpcEnvelope("notifications/initialized", JsonNodeFactory.instance.objectNode(), false));
        } catch (RestClientException ignored) {
            // 部分轻量实现可能对通知返回 202/204 或空体
        }
        return sessionId;
    }

    private JsonNode rpc(String alias, SkillSettings.McpServerConfig cfg, String sessionId, String method, JsonNode params) {
        try {
            ResponseEntity<String> response = post(alias, cfg, sessionId, rpcEnvelope(method, params, true));
            return parseRpcResult(response.getBody());
        } catch (RestClientResponseException httpError) {
            int code = httpError.getStatusCode().value();
            if (sessionId != null && (code == 404 || code == 410)) {
                throw new SessionExpired();
            }
            throw new IllegalArgumentException("远程 MCP 请求失败 HTTP " + code);
        } catch (RestClientException error) {
            throw new IllegalArgumentException("远程 MCP 服务不可用: " + alias);
        }
    }

    private ResponseEntity<String> post(String alias, SkillSettings.McpServerConfig cfg, String sessionId, ObjectNode body) {
        RestClient client = httpClients.computeIfAbsent(alias, k -> {
            var factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofSeconds(3));
            factory.setReadTimeout(cfg.timeout());
            return RestClient.builder().requestFactory(factory).build();
        });
        return client.post().uri(cfg.url())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .headers(headers -> {
                    if (cfg.apiKey() != null && !cfg.apiKey().isBlank()) headers.setBearerAuth(cfg.apiKey());
                    if (sessionId != null && !sessionId.isBlank()) headers.set("Mcp-Session-Id", sessionId);
                })
                .body(body.toString())
                .retrieve()
                .toEntity(String.class);
    }

    private JsonNode parseRpcResult(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return JsonNodeFactory.instance.objectNode();
        }
        String jsonPayload = rawBody.strip();
        if (!jsonPayload.startsWith("{")) {
            // 兼容 Streamable HTTP 返回的 text/event-stream (SSE) 格式
            String lastData = null;
            for (String line : rawBody.split("\\R")) {
                if (line.startsWith("data:")) {
                    String candidate = line.substring(5).strip();
                    if (!candidate.isEmpty() && !"[DONE]".equals(candidate)) lastData = candidate;
                }
            }
            jsonPayload = lastData != null ? lastData : jsonPayload;
        }
        try {
            JsonNode root = json.readTree(jsonPayload);
            if (root.has("error") && !root.get("error").isNull()) {
                throw new IllegalArgumentException("MCP 错误: " + root.path("error").path("message").asText("未知错误"));
            }
            return root.path("result");
        } catch (IllegalArgumentException known) {
            throw known;
        } catch (Exception parseError) {
            throw new IllegalArgumentException("远程 MCP 响应 JSON 无效");
        }
    }

    private ObjectNode rpcEnvelope(String method, JsonNode params, boolean withId) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("jsonrpc", "2.0");
        if (withId) node.put("id", ids.getAndIncrement());
        node.put("method", method);
        if (params != null) node.set("params", params);
        return node;
    }

    private static Effect resolveEffect(SkillSettings.McpServerConfig cfg, String remoteName) {
        if (cfg.readOnlyTools().contains(remoteName)) return Effect.READ_ONLY;
        try {
            return Effect.valueOf(cfg.defaultEffect().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return Effect.EXTERNAL;
        }
    }

    private static JsonNode normalizeSchema(JsonNode raw) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("type", "object");
        ObjectNode props = JsonNodeFactory.instance.objectNode();
        if (raw != null && raw.path("properties").isObject()) {
            raw.path("properties").properties().forEach(entry -> {
                String type = entry.getValue().path("type").asText("string");
                if (!SUPPORTED_TYPES.contains(type)) type = "string";
                props.set(entry.getKey(), JsonNodeFactory.instance.objectNode().put("type", type));
            });
        }
        out.set("properties", props);
        ArrayNode req = JsonNodeFactory.instance.arrayNode();
        if (raw != null && raw.path("required").isArray()) {
            raw.path("required").forEach(item -> {
                String name = item.asText("");
                if (props.has(name)) req.add(name);
            });
        }
        out.set("required", req);
        return out;
    }

    private static JsonNode defaultOutputSchema() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("type", "object");
        ObjectNode props = JsonNodeFactory.instance.objectNode();
        props.set("text", JsonNodeFactory.instance.objectNode().put("type", "string"));
        props.set("raw", JsonNodeFactory.instance.objectNode().put("type", "object"));
        out.set("properties", props);
        out.set("required", JsonNodeFactory.instance.arrayNode());
        return out;
    }

    private static String extractText(JsonNode result) {
        JsonNode content = result.path("content");
        if (!content.isArray()) return result.toString();
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : content) {
            if ("text".equals(item.path("type").asText())) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(item.path("text").asText(""));
            }
        }
        return sb.isEmpty() ? result.toString() : sb.toString();
    }

    private static String normalizeName(String name) {
        String normalized = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
        if (normalized.isEmpty() || !Character.isLetter(normalized.charAt(0))) {
            normalized = "t_" + normalized;
        }
        return normalized;
    }

    private static String aliasOf(String capabilityId) {
        int dot = capabilityId.indexOf('.');
        require(dot > 0, "无效的能力标识 " + capabilityId);
        return capabilityId.substring(0, dot);
    }

    private SkillSettings.McpServerConfig configOf(String alias) {
        SkillSettings.McpServerConfig cfg = settings.mcp().clients().get(alias);
        require(cfg != null && cfg.url() != null && !cfg.url().isBlank(), "未配置远程 MCP Server: " + alias);
        return cfg;
    }

    private static final class SessionExpired extends RuntimeException {}
}
