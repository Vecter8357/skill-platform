package com.melon.skill.access;

import com.melon.skill.config.MemorySettings;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public record MemoryAccess(MemorySettings settings) {
    public enum Role { HOST, SCRIPT }

    public Role ingestion(String authorization) {
        if (matches(authorization, settings.hostToken())) return Role.HOST;
        if (matches(authorization, settings.scriptToken())) return Role.SCRIPT;
        throw denied();
    }

    public boolean admin(String authorization) {
        return matches(authorization, settings.adminToken());
    }

    boolean reader(String authorization) {
        return matches(authorization, settings.readerToken()) || matches(authorization, settings.hostToken())
                || matches(authorization, settings.scriptToken()) || admin(authorization);
    }

    /** 使用令牌指纹关联运行，数据库无需保存原令牌。 */
    public static String owner(String authorization) {
        return Digests.sha256(authorization.getBytes(StandardCharsets.UTF_8));
    }

    public void requireAdmin(String authorization) {
        if (!admin(authorization)) throw denied();
    }

    public void requireReader(String authorization) {
        if (!reader(authorization)) throw denied();
    }

    private static boolean matches(String authorization, String secret) {
        return authorization != null && secret != null && !secret.isBlank()
                && MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
                ("Bearer " + secret).getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少 Skill Memory 权限");
    }
}
