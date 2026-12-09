package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.melon.skill.config.SkillSettings;
import com.melon.skill.mcp.McpCapabilityClient;
import com.melon.skill.storage.SkillStore;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.Map;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill 能力目录服务，解析本地连接器或 MCP 远程能力定义。
 */

@Service
public final class SkillCapabilities {
    private final SkillStore store;
    private final SkillSettings settings;
    private final McpCapabilityClient mcpClient;
    private final RestClient client;

    SkillCapabilities(SkillStore store, SkillSettings settings, McpCapabilityClient mcpClient) {
        this.store = store;
        this.settings = settings;
        this.mcpClient = mcpClient;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(12));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    Capability requireEnabled(Node node) {
        Capability current = find(node.target());
        require(current.enabled(), "能力已禁用 " + node.target());
        require(current.version() == node.version() && current.effect() == node.effect(), "能力契约已变更 " + node.target());
        return current;
    }

    /** 先查内置能力，再通过已配置的前缀查外部能力契约。 */
    public Capability find(String id) {
        capability(id);
        boolean enabled = store.get("capability-state", id, 0, Boolean.class).orElse(true);
        if ("text.normalize".equals(id) || "text.length".equals(id)) {
            Map<String, String> output = "text.length".equals(id) ? Map.of("length", "integer") : Map.of("text", "string");
            return new Capability(id, 1, Effect.READ_ONLY, enabled, objectSchema(Map.of("text", "string")), objectSchema(output));
        }
        if (mcpClient.handles(id)) {
            return mcpClient.find(id, enabled);
        }
        String base = connector(id);
        try {
            Capability remote = client.get().uri(base + "/capabilities/{id}", id).retrieve().body(Capability.class);
            require(remote != null && id.equals(remote.id()) && remote.version() > 0 && remote.effect() != null, "连接器返回的能力无效");
            schema(remote.inputSchema());
            schema(remote.outputSchema());
            return new Capability(id, remote.version(), remote.effect(), enabled && remote.enabled(), remote.inputSchema(), remote.outputSchema());
        } catch (RestClientException failure) {
            throw new IllegalArgumentException("连接器能力不可用 " + id);
        }
    }

    Capability setEnabled(String id, boolean enabled) {
        Capability current = find(id);
        store.transaction(() -> {
            store.save("capability-state", id, 0, enabled);
            return null;
        });
        return enabled ? find(id) : new Capability(id, current.version(), current.effect(), false,
                current.inputSchema(), current.outputSchema());
    }

    JsonNode invoke(Node node, JsonNode input, boolean approved, String idempotencyKey) {
        Capability current = requireEnabled(node);
        validate(input, current.inputSchema());
        require(current.effect() == Effect.READ_ONLY || approved, "当前操作需要审批");
        JsonNode output;
        switch (node.target()) {
            case "text.normalize" -> output = JsonNodeFactory.instance.objectNode()
                    .put("text", input.path("text").asText().strip().replaceAll("(?U)\\s+", " "));
            case "text.length" -> {
                String text = input.path("text").asText();
                output = JsonNodeFactory.instance.objectNode().put("length", text.codePointCount(0, text.length()));
            }
            default -> {
                if (mcpClient.handles(node.target())) {
                    output = mcpClient.invoke(node.target(), input, idempotencyKey);
                } else {
                    try {
                        output = client.post().uri(connector(node.target()) + "/capabilities/{id}/invoke", node.target())
                                .body(new Invocation(idempotencyKey, node.version(), node.effect(), input, approved))
                                .retrieve().body(JsonNode.class);
                    } catch (RestClientException failure) {
                        throw new IllegalArgumentException("能力执行未确认，请核对接入方结果 " + node.target());
                    }
                }
            }
        }
        validate(output, current.outputSchema());
        return output;
    }

    private String connector(String id) {
        String base = settings.connectors().get(id.substring(0, id.indexOf('.')));
        require(base != null && !base.isBlank(), "能力未绑定连接器 " + id);
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }
}
