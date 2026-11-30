package com.metricplatform.mcp;

import com.metricplatform.catalog.BuildGateway;
import com.metricplatform.identity.TenantScope;
import com.metricplatform.ontology.OntologyDiscoveryService;
import com.metricplatform.query.QueryService;
import com.metricplatform.security.PlatformPrincipal;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.*;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.*;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 逐请求认证的远程只读工具。独立的 stdio 工具不参与注册。 */
@Configuration
public class MetricMcpServer {
    public static final String PATH = "/api/mcp";
    private static final String PRINCIPAL = "platformPrincipal",
            CONTRACT = "contract/mcp/metric-qa.json",
            SERVER = "metric-platform",
            VERSION = "1.0";
    private static final String DEPLOYMENT_CHANGED = "DEPLOYMENT_CHANGED",
            ONTOLOGY_CHANGED = "ONTOLOGY_CHANGED",
            FORBIDDEN = "FORBIDDEN",
            UNDEPLOYED = "UNDEPLOYED",
            UNAVAILABLE = "UNAVAILABLE",
            NOT_FOUND = "NOT_FOUND",
            INVALID_ARGUMENT = "INVALID_ARGUMENT";
    private static final JsonMapper JSON =
            JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final JacksonMcpJsonMapper MAPPER = new JacksonMcpJsonMapper(JSON);

    record Catalog(
            /** 远程入口注册的工具清单。 */
            List<Tool> tools) {}

    record Problem(
            /** 客户端可识别的稳定业务码。 */
            String code,
            /** 面向调用方的诊断。 */
            String message,
            /** 原请求能否重试。 */
            boolean retryable) {}

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> metricMcpTransport() {
        var transport =
                HttpServletStatelessServerTransport.builder()
                        .jsonMapper(MAPPER)
                        .messageEndpoint(PATH)
                        .contextExtractor(
                                request ->
                                        McpTransportContext.create(
                                                Map.of(PRINCIPAL, PlatformPrincipal.current())))
                        .build();
        return new ServletRegistrationBean<>(transport, PATH);
    }

    @Bean(destroyMethod = "close")
    McpStatelessSyncServer metricQaServer(
            ServletRegistrationBean<HttpServletStatelessServerTransport> metricMcpTransport,
            MetricMcpTools tools)
            throws IOException {
        var builder =
                McpServer.sync(metricMcpTransport.getServlet())
                        .jsonMapper(MAPPER)
                        .serverInfo(SERVER, VERSION)
                        .capabilities(ServerCapabilities.builder().tools(false).build())
                        .validateToolInputs(false);
        try (var stream = new ClassPathResource(CONTRACT).getInputStream()) {
            for (var tool : JSON.readValue(stream, Catalog.class).tools()) {
                builder.toolCall(
                        tool,
                        (ctx, request) ->
                                dispatch(
                                        (PlatformPrincipal) ctx.get(PRINCIPAL),
                                        tool,
                                        request,
                                        tools));
            }
        }
        return builder.build();
    }

    private CallToolResult dispatch(
            PlatformPrincipal actor, Tool tool, CallToolRequest request, MetricMcpTools tools) {
        var previous = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        // SDK 调度可能换线程。回调仅继承登录身份，并在结束时恢复调用线程的上下文。
        try (var tenant = TenantScope.open(actor.tenantId())) {
            SecurityContextHolder.setContext(context);
            var args = request.arguments() == null ? Map.<String, Object>of() : request.arguments();
            if (!McpJsonDefaults.getSchemaValidator().validate(tool.inputSchema(), args).valid())
                throw new IllegalArgumentException("工具参数不符合输入契约");
            var value = tools.call(tool.name(), args);
            return new CallToolResult(
                    List.of(new TextContent(JSON.writeValueAsString(value))), false, value, null);
        } catch (RuntimeException ex) {
            var error = problem(ex);
            return new CallToolResult(
                    List.of(new TextContent(JSON.writeValueAsString(error))), true, null, null);
        } finally {
            if (previous.getAuthentication() == null) SecurityContextHolder.clearContext();
            else SecurityContextHolder.setContext(previous);
        }
    }

    static Problem problem(RuntimeException ex) {
        if (ex instanceof OntologyDiscoveryService.RevisionChanged)
            return new Problem(ONTOLOGY_CHANGED, "本体图已编辑，请重新读取对象", true);
        if (ex instanceof QueryService.MismatchedBuild)
            return new Problem(DEPLOYMENT_CHANGED, "生效构建已切换，请重新解析指标", true);
        if (ex instanceof BuildGateway.Failure failure) {
            var error = failure.error();
            return new Problem(error.code(), error.message(), error.retryable());
        }
        if (ex instanceof SecurityException || ex instanceof AccessDeniedException)
            return new Problem(FORBIDDEN, "没有使用所选资产的权限", false);
        if (ex instanceof ResponseStatusException status) {
            return switch (status.getStatusCode().value()) {
                case 410 -> new Problem(DEPLOYMENT_CHANGED, "生效构建已切换，请重新解析指标", true);
                case 409 -> new Problem(UNDEPLOYED, "环境没有生效构建", false);
                default -> new Problem(UNAVAILABLE, "暂时无法核实当前环境", true);
            };
        }
        if (ex instanceof NoSuchElementException) return new Problem(NOT_FOUND, "环境或资源不存在", false);
        if (ex instanceof IllegalArgumentException)
            return new Problem(INVALID_ARGUMENT, "工具参数无效", false);
        return new Problem(UNAVAILABLE, "平台暂时无法完成请求", true);
    }
}
