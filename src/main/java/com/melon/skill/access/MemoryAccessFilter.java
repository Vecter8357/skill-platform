package com.melon.skill.access;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
/**
 * Memory HTTP 请求过滤器：开放协议规定的外部路由，其余 Memory 路由要求管理员权限。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryAccessFilter extends OncePerRequestFilter {
    private final MemoryAccess access;

    MemoryAccessFilter(MemoryAccess access) {
        this.access = access;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String method = request.getMethod();
        String auth = request.getHeader("Authorization");
        // 外部读取与上报路由对所有外部 Agent 公开，仅管理端路由保留管理员权限。
        if (!path.startsWith("/v1/") || path.startsWith("/v1/memory-admin/")
                || path.startsWith("/v1/memories/") || path.equals("/v1/events/trace")
                || path.equals("/v1/events/task-context") || path.startsWith("/v1/events/task-context/")
                || path.equals("/v1/events/decision-summary") || path.equals("/v1/events/experience-completed")
                || path.equals("/v1/events/run-completed") || path.equals("/v1/memory-feedback")
                || externalRoute(method, path) || access.admin(auth)) {
            chain.doFilter(request, response);
            return;
        }
        response.sendError(403);
    }

    private static boolean externalRoute(String method, String path) {
        return method.equals("GET") && (path.equals("/v1/skills") || path.equals("/v1/signing-key")
                || path.matches("/v1/skills/[a-z0-9-]+/versions/[0-9]+(/export)?")
                || path.matches("/v1/(skill-runs|capabilities)/[a-z0-9._-]+"))
                || method.equals("POST") && (path.equals("/v1/skill-runs") || path.equals("/v1/skills/match"));
    }
}
