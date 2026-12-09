package com.melon.skill.access;

import com.melon.skill.config.MemorySettings;
import com.melon.skill.memory.MemoryTrace;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
/**
 * Skill Memory 的访问控制服务，区分宿主与脚本事件，并通过令牌校验管理员权限。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public record MemoryAccess(MemorySettings settings) {
    public enum Role { HOST, SCRIPT }

    public static final String PUBLIC_OWNER = "public";

    public static Role roleFor(MemoryTrace.Type type) {
        return type == MemoryTrace.Type.SKILL_STARTED
                || type == MemoryTrace.Type.SKILL_RESULT
                || type == MemoryTrace.Type.SKILL_OBSERVATION
                ? Role.SCRIPT
                : Role.HOST;
    }

    public boolean admin(String authorization) {
        return matches(authorization, settings.adminToken());
    }

    /** 使用令牌指纹或公开标识关联运行，数据库无需保存原令牌。 */
    public static String owner(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return PUBLIC_OWNER;
        }
        return Digests.sha256(authorization.getBytes(StandardCharsets.UTF_8));
    }

    public void requireAdmin(String authorization) {
        requireAdmin(authorization, settings);
    }

    public static void requireAdmin(String authorization, MemorySettings settings) {
        if (!matches(authorization, settings.adminToken())) throw denied();
    }

    private static boolean matches(String authorization, String secret) {
        return authorization != null && secret != null && !secret.isBlank()
                && MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
                ("Bearer " + secret).getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "缺少 Skill Memory 管理员权限");
    }
}
