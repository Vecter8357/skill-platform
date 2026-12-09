package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;
import java.util.Map;
/**
 * Skill Platform 的统一配置属性，包含连接器、可信密钥、MCP 和匹配策略。
 */

@ConfigurationProperties("skill-platform")
public record SkillSettings(Map<String, String> connectors, Map<String, String> trustedKeys,
                            String embeddingUrl, String embeddingModel, String embeddingKey,
                            McpSettings mcp, MatchingSettings matching) {
    public record McpSettings(boolean serverEnabled, Map<String, McpServerConfig> clients) {
        public McpSettings {
            clients = clients == null ? Map.of() : Map.copyOf(clients);
        }
    }

    public record McpServerConfig(String url, String apiKey, String defaultEffect,
                                  List<String> readOnlyTools, Duration timeout, Duration listTtl) {
        public McpServerConfig {
            defaultEffect = (defaultEffect == null || defaultEffect.isBlank()) ? "EXTERNAL" : defaultEffect;
            readOnlyTools = readOnlyTools == null ? List.of() : List.copyOf(readOnlyTools);
            timeout = (timeout == null || timeout.isNegative() || timeout.isZero()) ? Duration.ofSeconds(15) : timeout;
            listTtl = (listTtl == null || listTtl.isNegative() || listTtl.isZero()) ? Duration.ofMinutes(5) : listTtl;
        }
    }

    public record MatchingSettings(double structureWeight, double similarityWeight, double minScore,
                                   double autoScore, double autoMargin, int cacheMaxSize,
                                   Duration cacheTtl, int topK) {
        public static MatchingSettings defaults() {
            return new MatchingSettings(0.6, 0.4, 0.88, 0.94, 0.02, 2048, Duration.ofHours(6), 10);
        }

        public MatchingSettings {
            if (structureWeight <= 0 && similarityWeight <= 0) {
                structureWeight = 0.6;
                similarityWeight = 0.4;
            }
            if (minScore <= 0) minScore = 0.88;
            if (autoScore <= 0) autoScore = 0.94;
            if (autoMargin < 0) autoMargin = 0.02;
            if (cacheMaxSize <= 0) cacheMaxSize = 2048;
            if (cacheTtl == null || cacheTtl.isNegative() || cacheTtl.isZero()) cacheTtl = Duration.ofHours(6);
            if (topK <= 0) topK = 10;
        }
    }

    public SkillSettings {
        connectors = connectors == null ? Map.of() : Map.copyOf(connectors);
        trustedKeys = trustedKeys == null ? Map.of() : Map.copyOf(trustedKeys);
        mcp = mcp == null ? new McpSettings(true, Map.of()) : mcp;
        matching = matching == null ? MatchingSettings.defaults() : matching;
    }
}
