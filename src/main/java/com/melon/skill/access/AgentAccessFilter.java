package com.melon.skill.access;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Agent 身份与管理权限分离。未配置时保留本机匿名接入。 */
@Component
public final class AgentAccessFilter extends OncePerRequestFilter {
    private final Set<String> owners;
    private final Set<String> origins;

    AgentAccessFilter(@Value("${skill-platform.memory.agent-tokens:}") String tokens,
                      @Value("${skill-platform.mcp.origins:}") String allowedOrigins) {
        owners = csv(tokens).stream().map(t -> MemoryAccess.owner("Bearer " + t)).collect(Collectors.toSet());
        origins = csv(allowedOrigins);
    }

    private static Set<String> csv(String s) {
        return Arrays.stream(s.split(",")).map(String::strip).filter(v -> !v.isEmpty()).collect(Collectors.toSet());
    }

    public boolean authorizedOwner(String owner) {
        return owner!=null && owners.contains(owner);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI().substring(request.getContextPath().length());
        boolean mcp = path.equals("/mcp");
        if (mcp || path.startsWith("/v1/")) response.setHeader("Cache-Control","no-store");
        String origin = request.getHeader("Origin");
        if (mcp && origin != null && !origins.contains(origin)) {
            response.sendError(403);
            return;
        }
        if ((mcp || path.startsWith("/v1/turns/") || path.startsWith("/v1/events/") || path.startsWith("/v1/skills"))
                && !owners.isEmpty() && !authorizedOwner(MemoryAccess.owner(request.getHeader("Authorization")))) {
            response.sendError(401);
            return;
        }
        chain.doFilter(request, response);
    }
}
