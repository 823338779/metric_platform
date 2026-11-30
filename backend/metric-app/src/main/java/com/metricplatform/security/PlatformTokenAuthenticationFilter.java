package com.metricplatform.security;

import com.metricplatform.identity.TenantScope;
import com.metricplatform.identity.auth.PlatformAuthenticationService;
import com.metricplatform.mcp.MetricMcpServer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public final class PlatformTokenAuthenticationFilter extends OncePerRequestFilter {
    private static final String PREFIX = "Bearer ";
    private static final String AGENT_MCP = "/api/mcp", SELF = "/api/v1/auth/me", GET = "GET";

    private final PlatformAuthenticationService authentication;

    public PlatformTokenAuthenticationFilter(PlatformAuthenticationService authentication) {
        this.authentication = authentication;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        // 远程 MCP 允许服务端客户端及平台同源浏览器，跨源请求在进入工具分派前拒绝。
        if (MetricMcpServer.PATH.equals(request.getServletPath())
                && CorsUtils.isCorsRequest(request)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        if (SecurityContextHolder.getContext().getAuthentication() == null
                && header != null
                && header.startsWith(PREFIX)) {
            try {
                PlatformPrincipal principal =
                        authentication.authenticate(header.substring(PREFIX.length()).trim());
                // 静态凭据只授予 MCP 与本人身份验证入口。
                String path = request.getRequestURI().substring(request.getContextPath().length());
                if (principal.agentAccess()
                        && !AGENT_MCP.equals(path)
                        && !(GET.equals(request.getMethod()) && SELF.equals(path))) {
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                    return;
                }
                SecurityContextHolder.getContext()
                        .setAuthentication(
                                new UsernamePasswordAuthenticationToken(
                                        principal, null, java.util.List.of()));
            } catch (BadCredentialsException invalidToken) {
                SecurityContextHolder.clearContext();
            }
        }
        var authenticated = SecurityContextHolder.getContext().getAuthentication();
        // 业务 SQL 的租户来自已验证身份，请求结束时必须清理线程上的作用域。
        if (authenticated != null
                && authenticated.isAuthenticated()
                && authenticated.getPrincipal() instanceof PlatformPrincipal principal) {
            try (var scope = TenantScope.open(principal.tenantId())) {
                chain.doFilter(request, response);
            }
        } else {
            chain.doFilter(request, response);
        }
    }
}
