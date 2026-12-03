package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

@ConfigurationProperties("skill-platform")
public record SkillSettings(Map<String, String> connectors, Map<String, String> trustedKeys,
                            String embeddingUrl, String embeddingModel, String embeddingKey) {
    public SkillSettings {
        connectors = connectors == null ? Map.of() : Map.copyOf(connectors);
        trustedKeys = trustedKeys == null ? Map.of() : Map.copyOf(trustedKeys);
    }
}
