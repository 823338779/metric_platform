package com.metricplatform.mcp;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.environment.AssetOwnership;
import com.metricplatform.environment.EnvironmentBuildGateway;
import com.metricplatform.identity.TenantScope;
import com.metricplatform.identity.auth.PlatformAuthenticationService;
import com.metricplatform.query.QueryAuditRepository;
import com.metricplatform.query.QueryService;
import com.metricplatform.security.PlatformPrincipal;
import com.metricplatform.security.PlatformSecurityConfig;
import com.metricplatform.security.PlatformTokenAuthenticationFilter;
import com.metricplatform.security.TenantAssets;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.*;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

@SpringBootTest(
        classes = MetricMcpProtocolTest.ServerConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("mcp-protocol-test")
class MetricMcpProtocolTest {
    /** 使用生产安全链、Servlet 和业务用例；测试替身仅替代身份、存储及引擎端口。 */
    @Configuration(proxyBeanMethods = false)
    @Profile("mcp-protocol-test")
    @EnableWebMvc
    @Import({
        PlatformSecurityConfig.class,
        PlatformTokenAuthenticationFilter.class,
        MetricMcpServer.class,
        MetricMcpTools.class,
        QueryService.class,
        TenantAssets.class
    })
    @ImportAutoConfiguration({
        TomcatServletWebServerAutoConfiguration.class,
        SecurityFilterAutoConfiguration.class
    })
    static class ServerConfiguration {}

    @LocalServerPort int port;
    @MockitoBean PlatformAuthenticationService authentication;
    @MockitoBean QueryEnvironmentResolver environments;
    @MockitoBean BuildGateway gateway;
    @MockitoBean com.metricplatform.catalog.DatasetPolicyResolver policies;
    @MockitoBean AssetAccessService access;
    @MockitoBean AssetOwnership ownership;
    @MockitoBean AssetGrantRepository grants;
    @MockitoBean EnvironmentBuildGateway builds;
    @MockitoBean QueryAuditRepository audit;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HEADER = "Authorization", PREFIX = "Bearer ";

    private McpSyncClient client(String tenant) {
        var principal =
                new PlatformPrincipal(
                        UUID.randomUUID(),
                        tenant,
                        tenant,
                        UUID.randomUUID(),
                        1,
                        tenant,
                        PlatformPrincipal.Role.READ_ONLY);
        when(authentication.authenticate(tenant)).thenReturn(principal);
        var transport =
                HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                        .endpoint(MetricMcpServer.PATH)
                        .openConnectionOnStartup(false)
                        .requestBuilder(HttpRequest.newBuilder().header(HEADER, PREFIX + tenant))
                        .build();
        var client = McpClient.sync(transport).build();
        client.initialize();
        return client;
    }

    @Test
    void publishesOnlyQueryMetrics() throws Exception {
        try (var client = client("tn_00001")) {
            assertThat(client.listTools().tools())
                    .extracting(Tool::name)
                    .containsExactly("query_metrics");
            var published =
                    JSON.readTree(
                                    new ClassPathResource("contract/mcp/metric-qa.json")
                                            .getInputStream())
                            .get("tools");
            var tool = client.listTools().tools().getFirst();
            assertThat(tool.description()).isEqualTo(published.get(0).get("description").asText());
            assertThat((JsonNode) JSON.valueToTree(tool.inputSchema()))
                    .isEqualTo(published.get(0).get("inputSchema"));
            assertThat((JsonNode) JSON.valueToTree(tool.outputSchema()))
                    .isEqualTo(published.get(0).get("outputSchema"));
            var invalid = client.callTool(new CallToolRequest("query_metrics", Map.of()));
            assertThat(invalid.isError()).isTrue();
            assertThatThrownBy(
                            () -> client.callTool(new CallToolRequest("search_metrics", Map.of())))
                    .isInstanceOf(io.modelcontextprotocol.spec.McpError.class)
                    .hasMessageContaining("Unknown tool");
            verifyNoInteractions(environments);
        }
    }

    @Test
    void rejectsAnonymousBeforeDispatch() throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create("http://localhost:" + port + MetricMcpServer.PATH))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
        assertThat(
                        HttpClient.newHttpClient()
                                .send(request, HttpResponse.BodyHandlers.discarding())
                                .statusCode())
                .isEqualTo(401);
        verifyNoInteractions(environments);
    }

    @Test
    void keepsCallerIdentityAcrossDispatch() throws Exception {
        when(environments.resolve(id(1), id(11)))
                .thenAnswer(
                        invocation -> {
                            String tenant = TenantScope.require();
                            assertThat(PlatformPrincipal.current().subject()).isEqualTo(tenant);
                            return new QueryEnvironmentResolver.Scope(
                                    id(1), tenant, id(11), "Asia/Shanghai");
                        });
        when(ownership.hasBuild(anyString(), eq(id(11)))).thenReturn(true);
        when(access.check(eq(id(11)), any())).thenAnswer(i -> i.getArgument(1));
        when(gateway.queryMetrics(eq(id(11)), any(), any()))
                .thenReturn(
                        new ResultPage(
                                id(11),
                                QueryMode.QUERY,
                                "abc",
                                "Asia/Shanghai",
                                Map.of(
                                        "startTime",
                                        "2026-01-01T00:00:00Z",
                                        "endTime",
                                        "2026-01-02T00:00:00Z"),
                                null,
                                List.of(),
                                List.of(),
                                false));
        when(policies.resolve(eq(id(11)), any()))
                .thenReturn(new DatasetPolicyContext(id(11), List.of(), List.of()));
        try (var first = client("tn_00011");
                var second = client("tn_00012");
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures =
                    executor.invokeAll(
                            List.<Callable<String>>of(() -> name(first), () -> name(second)));
            assertThat(futures.getFirst().get()).isEqualTo("tn_00011");
            assertThat(futures.getLast().get()).isEqualTo("tn_00012");
        }
    }

    @Test
    void runsPublishedQueryExamples() throws Exception {
        var examples =
                JSON.readTree(new ClassPathResource("contract/mcp/examples.json").getInputStream())
                        .get("examples");
        var env = id(1);
        var build = id(11);
        var scope = new QueryEnvironmentResolver.Scope(env, "生产", build, "Asia/Shanghai");
        when(environments.resolve(env, null)).thenReturn(scope);
        when(environments.resolve(env, build)).thenReturn(scope);
        when(ownership.hasBuild(anyString(), eq(build))).thenReturn(true);
        when(access.check(eq(build), any())).thenAnswer(i -> i.getArgument(1));
        when(policies.resolve(eq(build), any()))
                .thenReturn(new DatasetPolicyContext(build, List.of(), List.of()));
        org.mockito.stubbing.Answer<ResultPage> queryResult =
                i -> {
                    QueryRequest request = i.getArgument(1);
                    int index =
                            switch (request.mode()) {
                                case EXPLAIN -> 2;
                                case QUERY -> {
                                    if (request.groupBy() != null) yield 1;
                                    yield request.filters() == null ? 0 : 3;
                                }
                                default -> throw new AssertionError();
                            };
                    var body = examples.get(index).at("/result/structuredContent");
                    return new ResultPage(
                            build,
                            request.mode(),
                            body.path("commitSha").textValue(),
                            scope.businessTimezone(),
                            JSON.convertValue(
                                    body.get("normalizedTimeRange"),
                                    new TypeReference<Map<String, String>>() {}),
                            body.path("sql").textValue(),
                            JSON.convertValue(
                                    body.get("columns"),
                                    new TypeReference<List<Map<String, Object>>>() {}),
                            JSON.convertValue(
                                    body.get("rows"), new TypeReference<List<List<Object>>>() {}),
                            body.path("resultTruncated").booleanValue());
                };
        when(gateway.query(eq(build), any())).thenAnswer(queryResult);
        when(gateway.queryMetrics(eq(build), any(), any())).thenAnswer(queryResult);
        try (var client = client("tn_00013")) {
            var tool = client.listTools().tools().getFirst();
            JsonNode listedExamples = JSON.valueToTree(tool.inputSchema()).path("examples");
            assertThat(listedExamples.isArray()).isTrue();
            assertThat(listedExamples)
                    .containsExactly(
                            examples.at("/0/call/arguments"), examples.at("/1/call/arguments"));
            assertThat(listedExamples.get(0).has("expectedBuildId")).isFalse();
            JsonNode resultExamples = JSON.valueToTree(tool.outputSchema()).path("examples");
            assertThat(resultExamples)
                    .containsExactly(
                            examples.at("/1/result/structuredContent"),
                            examples.at("/2/result/structuredContent"));
            for (int i = 0; i < examples.size(); i++) {
                var sample = examples.get(i);
                var call = sample.get("call");
                var args =
                        JSON.convertValue(
                                call.get("arguments"), new TypeReference<Map<String, Object>>() {});
                if (i == 4) doThrow(new SecurityException()).when(access).check(eq(build), any());
                if (i == 5)
                    when(environments.resolve(env, build))
                            .thenThrow(QueryEnvironmentResolver.changed());
                var actual =
                        client.callTool(
                                CallToolRequest.builder(call.get("name").asText())
                                        .arguments(args)
                                        .build());
                assertThat(actual.isError())
                        .as(call.toString())
                        .isEqualTo(sample.at("/result/isError").booleanValue());
                assertThat(JSON.readTree(((TextContent) actual.content().getFirst()).text()))
                        .isEqualTo(JSON.readTree(sample.at("/result/content/0/text").textValue()));
                if (!actual.isError())
                    assertThat((JsonNode) JSON.valueToTree(actual.structuredContent()))
                            .as(call.toString())
                            .isEqualTo(sample.at("/result/structuredContent"));
                if (!actual.isError()) {
                    assertThat(
                                    io.modelcontextprotocol.json.McpJsonDefaults
                                            .getSchemaValidator()
                                            .validate(
                                                    tool.outputSchema(), actual.structuredContent())
                                            .valid())
                            .as(tool.name())
                            .isTrue();
                }
                if (i == 0) {
                    var first = JSON.valueToTree(actual.structuredContent());
                    assertThat(listedExamples.at("/1/expectedBuildId"))
                            .isEqualTo(first.at("/scope/buildId"));
                    args.put("expectedBuildId", first.at("/scope/buildId").asText());
                    verifyGroupedReceipts(client, args, JSON.valueToTree(tool.inputSchema()));
                }
            }
        }
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-4000-8000-%012d".formatted(n));
    }

    private static AssetGrantRepository.Asset member(
            BuildContracts.DeploymentKey target,
            int n,
            String kind,
            String node,
            String name,
            String dimension) {
        return new AssetGrantRepository.Asset(
                id(n),
                id(99),
                target,
                new AssetGrantRepository.Entry(kind, node, dimension, name, ""),
                true);
    }

    @Test
    void topThreeQueryRechecksTheReadersGrant() throws Exception {
        var env = id(1);
        var build = id(11);
        var tenant = "tn_00018";
        var scope = new QueryEnvironmentResolver.Scope(env, "生产", build, "Asia/Shanghai");
        var target = new DeploymentKey("sample", env, "main");
        when(environments.resolve(eq(env), nullable(UUID.class))).thenReturn(scope);
        when(ownership.hasEnvironment(tenant, env)).thenReturn(true);
        when(ownership.hasBuild(tenant, build)).thenReturn(true);
        when(ownership.hasBuild(tenant, env, build)).thenReturn(true);
        var pointer = mock(DeploymentTargetView.class);
        when(pointer.repository()).thenReturn(target.repository());
        when(pointer.environmentId()).thenReturn(env);
        when(pointer.branchName()).thenReturn(target.branchName());
        when(pointer.activeBuildId()).thenReturn(build);
        when(gateway.current(target)).thenReturn(pointer);
        when(grants.target(build)).thenReturn(target);
        when(grants.ready(build)).thenReturn(true);
        var metric = member(target, 71, "METRIC", "metric.sample.net_sales", "net_sales", "");
        var channel =
                member(
                        target,
                        72,
                        "DIMENSION",
                        "semantic_model.sample.orders",
                        "orders",
                        "channel");
        var region =
                member(target, 73, "DIMENSION", "semantic_model.sample.orders", "orders", "region");
        when(grants.members(eq(build), any())).thenReturn(List.of(metric, channel, region));
        var opts = List.of(option("channel", "order_channel"), option("region", "sales_region"));
        when(gateway.availableDimensions(eq(build), any()))
                .thenReturn(new AvailableDimensionsView(build, List.of("net_sales"), opts));
        // 复用真实 AssetAccessService 和 QueryService；仅授权仓储与引擎端口使用测试数据。
        var authorization =
                new AssetAccessService(
                        new DeployedAssets(grants, ownership, gateway), grants, gateway);
        when(access.check(eq(build), any()))
                .thenAnswer(a -> authorization.check(build, a.getArgument(1)));
        when(policies.resolve(eq(build), any()))
                .thenReturn(new DatasetPolicyContext(build, List.of(), List.of()));
        org.mockito.stubbing.Answer<ResultPage> queryResult =
                inv -> {
                    QueryRequest body = inv.getArgument(1);
                    var rows = List.<List<Object>>of(List.of("官网", 12));
                    var range = new HashMap<String, String>();
                    range.put("startTime", null);
                    range.put("endTime", null);
                    return new ResultPage(
                            build,
                            body.mode(),
                            "abc",
                            "Asia/Shanghai",
                            range,
                            null,
                            List.of(),
                            rows,
                            false);
                };
        when(gateway.queryMetrics(eq(build), any(), any())).thenAnswer(queryResult);
        try (var client = client(tenant)) {
            var base =
                    new HashMap<String, Object>(
                            Map.of(
                                    "environmentId",
                                    env.toString(),
                                    "expectedBuildId",
                                    build.toString()));
            var metrics = List.of("net_sales");
            String dim = "sales_region", filter = "order_channel";
            var request = new HashMap<String, Object>(base);
            request.putAll(
                    Map.of(
                            "metrics",
                            metrics,
                            "mode",
                            "QUERY",
                            "groupBy",
                            List.of(Map.of("optionId", dim)),
                            "filters",
                            List.of(Map.of("optionId", filter, "operator", "=", "value", "EAST")),
                            "orderBy",
                            List.of(Map.of("fieldId", metrics.getFirst(), "direction", "DESC")),
                            "limit",
                            3));
            var result = success(client, request);
            assertThat(result.at("/appliedQuery/orderBy/0/direction").asText()).isEqualTo("DESC");
            assertThat(result.at("/appliedQuery/limit").intValue()).isEqualTo(3);
            verify(gateway)
                    .queryMetrics(
                            eq(build),
                            argThat(
                                    q ->
                                            q.mode() == QueryMode.QUERY
                                                    && q.limit() == 3
                                                    && "DESC"
                                                            .equals(
                                                                    q.orderBy()
                                                                            .getFirst()
                                                                            .direction()
                                                                            .toString())),
                            any());
            var auditedReader = authentication.authenticate(tenant).identityId();
            verify(audit).record(any(), eq(build), eq(auditedReader), anyString(), eq("SUCCEEDED"));
            var invalid = new HashMap<>(request);
            invalid.put("groupBy", List.of(Map.of("optionId", channel.assetId().toString())));
            assertForbidden(client, invalid);
            when(grants.members(eq(build), any())).thenReturn(List.of(metric, region));
            assertForbidden(client, request);
            verify(gateway).queryMetrics(eq(build), any(), any());
        }
    }

    private static Map<String, Object> option(String name, String id) {
        return Map.of(
                "name",
                name,
                "optionId",
                id,
                "displayName",
                name,
                "semanticModelName",
                "orders",
                "dimensionType",
                "categorical",
                "operators",
                List.of("="),
                "granularities",
                List.of());
    }

    private static JsonNode success(McpSyncClient client, Map<String, Object> args) {
        var result = client.callTool(new CallToolRequest("query_metrics", args));
        assertThat(result.isError()).as(result.content().toString()).isFalse();
        return JSON.valueToTree(result.structuredContent());
    }

    private static void assertForbidden(McpSyncClient client, Map<String, Object> request)
            throws Exception {
        var result = client.callTool(new CallToolRequest("query_metrics", request));
        assertThat(result.isError()).isTrue();
        assertThat(
                        JSON.readTree(((TextContent) result.content().getFirst()).text())
                                .get("code")
                                .asText())
                .isEqualTo("FORBIDDEN");
    }

    private void verifyGroupedReceipts(
            McpSyncClient client, Map<String, Object> args, JsonNode schema) throws Exception {
        for (var groups : schema.at("/properties/groupBy/examples")) {
            var query = new LinkedHashMap<>(args);
            query.put("groupBy", JSON.convertValue(groups, List.class));
            var group = groups.get(0);
            String field = group.path("optionId").asText();
            if (group.has("bindings")) {
                query.put(
                        "metrics",
                        group.get("bindings").properties().stream()
                                .map(Map.Entry::getKey)
                                .toList());
                field = group.get("name").asText();
            }
            query.put("orderBy", List.of(Map.of("fieldId", field, "direction", "ASC")));
            var result = success(client, query).get("appliedQuery");
            assertThat(result.get("groupBy")).isEqualTo(groups);
            assertThat(result.get("orderBy")).isEqualTo(JSON.valueToTree(query.get("orderBy")));
        }
    }

    private String name(McpSyncClient client) {
        return success(
                        client,
                        Map.of(
                                "environmentId",
                                id(1).toString(),
                                "expectedBuildId",
                                id(11).toString(),
                                "metrics",
                                List.of("revenue")))
                .at("/scope/environmentName")
                .asText();
    }
}
