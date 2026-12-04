package com.melon.skill.access;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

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
        // Memory 路由由各控制器校验角色。这里限制现有 Skill API 的外部访问面。
        if (!path.startsWith("/v1/") || path.startsWith("/v1/memory-admin/")
                || path.startsWith("/v1/memories/") || path.equals("/v1/events/trace") || path.equals("/v1/events/task-context")
                || path.startsWith("/v1/events/task-context/")
                || path.equals("/v1/events/decision-summary")
                || path.equals("/v1/events/experience-completed") || path.equals("/v1/memory-feedback") || access.admin(auth)) {
            chain.doFilter(request, response);
            return;
        }
        if (method.equals("POST") && path.equals("/v1/events/run-completed")) {
            try {
                if (access.ingestion(auth) != MemoryAccess.Role.HOST) {
                    response.sendError(403);
                    return;
                }
            } catch (ResponseStatusException denied) {
                response.sendError(403);
                return;
            }
        } else if (!access.reader(auth) || !externalRoute(method, path)) {
            response.sendError(403);
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean externalRoute(String method, String path) {
        return method.equals("GET") && (path.equals("/v1/skills") || path.equals("/v1/signing-key")
                || path.matches("/v1/skills/[a-z0-9-]+/versions/[0-9]+(/export)?")
                || path.matches("/v1/(skill-runs|capabilities)/[a-z0-9._-]+"))
                || method.equals("POST") && (path.equals("/v1/skill-runs") || path.equals("/v1/skills/match"));
    }
}
