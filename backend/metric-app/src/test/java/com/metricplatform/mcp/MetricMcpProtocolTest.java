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
import com.metricplatform.ontology.*;
import com.metricplatform.ontology.OntologyContracts.*;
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
        AssetDiscoveryService.class,
        OntologyDiscoveryService.class,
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
    @MockitoBean OntologyStore graph;
    @MockitoBean OntologyBindingService binding;
    @MockitoBean EnvironmentBuildGateway builds;
    @MockitoBean QueryAuditRepository audit;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LIST = "list_query_environments",
            SOURCE = "get_query_environment_source",
            HEADER = "Authorization",
            PREFIX = "Bearer ";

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
    void discoversElevenToolsIncludingEnvironmentAndResourceSource() throws Exception {
        try (var client = client("tn_00001")) {
            assertThat(client.listTools().tools())
                    .hasSize(11)
                    .extracting(Tool::name)
                    .containsExactlyInAnyOrder(
                            LIST,
                            SOURCE,
                            "read_resource_source",
                            "search_metrics",
                            "get_metric_definition",
                            "list_metric_dimensions",
                            "list_dimension_values",
                            "query_metrics",
                            "search_assets",
                            "list_ontology_objects",
                            "get_ontology_topology");
            var published =
                    JSON.readTree(
                                    new ClassPathResource("contract/mcp/metric-qa.json")
                                            .getInputStream())
                            .get("tools");
            var tools = client.listTools().tools();
            var source =
                    tools.stream().filter(t -> SOURCE.equals(t.name())).findFirst().orElseThrow();
            var input = JSON.valueToTree(source.inputSchema());
            assertThat(input.at("/required")).isEqualTo(JSON.valueToTree(List.of("environmentId")));
            for (var field : List.of("environmentId", "expectedBuildId"))
                assertThat(input.at("/properties/" + field + "/format").asText()).isEqualTo("uuid");
            var schema = JSON.valueToTree(source.outputSchema());
            var fields =
                    List.of(
                            "environmentId",
                            "environmentName",
                            "repository",
                            "branchName",
                            "activeBuildId",
                            "activeCommitSha");
            assertThat(JSON.convertValue(schema.get("required"), String[].class))
                    .containsExactlyInAnyOrderElementsOf(fields);
            assertThat(schema.get("properties").size()).isEqualTo(fields.size());
            assertThat(schema.get("additionalProperties").booleanValue()).isFalse();
            assertThat(input.get("additionalProperties").booleanValue()).isFalse();
            for (var field : List.of("environmentId", "activeBuildId"))
                assertThat(schema.at("/properties/" + field + "/format").asText())
                        .isEqualTo("uuid");
            var pattern =
                    java.util.regex.Pattern.compile(
                            schema.at("/properties/activeCommitSha/pattern").textValue());
            assertThat(pattern.matcher("a".repeat(40)).matches()).isTrue();
            assertThat(pattern.matcher("f".repeat(64)).matches()).isTrue();
            for (String invalid : List.of("a".repeat(39), "A".repeat(40), "b".repeat(41)))
                assertThat(pattern.matcher(invalid).matches()).isFalse();
            for (var spec : published) {
                var actual =
                        tools.stream()
                                .filter(t -> t.name().equals(spec.get("name").asText()))
                                .findFirst()
                                .orElseThrow();
                assertThat((JsonNode) JSON.valueToTree(actual.inputSchema()))
                        .isEqualTo(spec.get("inputSchema"));
                assertThat((JsonNode) JSON.valueToTree(actual.outputSchema()))
                        .isEqualTo(spec.get("outputSchema"));
            }
        }
    }

    @Test
    void rejectsAdditionalSourceArgumentsAndInvalidUuidsBeforeResolving() throws Exception {
        try (var client = client("tn_00025")) {
            for (Map<String, Object> args :
                    List.<Map<String, Object>>of(
                            Map.of("environmentId", id(1).toString(), "repository", "other"),
                            Map.of("environmentId", "1-1-1-1-1"),
                            Map.of(
                                    "environmentId",
                                    id(1).toString(),
                                    "expectedBuildId",
                                    "1-1-1-1-1"))) {
                var result = client.callTool(new CallToolRequest(SOURCE, args));
                assertThat(result.isError()).isTrue();
                assertThat(
                                JSON.readTree(((TextContent) result.content().getFirst()).text())
                                        .path("code")
                                        .asText())
                        .isEqualTo("INVALID_ARGUMENT");
            }
            verifyNoInteractions(environments, gateway);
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
        when(environments.list())
                .thenAnswer(
                        invocation -> {
                            String id = TenantScope.require();
                            assertThat(PlatformPrincipal.current().subject()).isEqualTo(id);
                            return List.of(
                                    new QueryEnvironmentResolver.Item(
                                            UUID.randomUUID(), id, "READY", UUID.randomUUID()));
                        });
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
    void sourceProtocolValidatesOffsetsAndPreservesArtifactErrors() throws Exception {
        var env = id(1);
        var build = id(11);
        var scope = new QueryEnvironmentResolver.Scope(env, "生产", build, "Asia/Shanghai");
        String tool = "read_resource_source",
                resource = "metric.demo.shared",
                raw = "🌱".repeat(3201);
        var args =
                Map.<String, Object>of(
                        "environmentId",
                        env.toString(),
                        "expectedBuildId",
                        build.toString(),
                        "resourceId",
                        resource);
        when(environments.resolve(env, build)).thenReturn(scope);
        when(gateway.resource(build, resource))
                .thenReturn(
                        new BuildContracts.ResourceView(
                                build,
                                resource,
                                Map.of(),
                                new BuildContracts.ResourceSource("models/metrics.yml", raw)));
        try (var client = client("tn_00013")) {
            var first = success(client, tool, args, Map.of());
            var second =
                    success(
                            client,
                            tool,
                            args,
                            Map.of("offset", first.at("/source/nextOffset").intValue()));
            assertThat(first.at("/source/content").asText() + second.at("/source/content").asText())
                    .isEqualTo(raw);
            var end = success(client, tool, args, Map.of("offset", 3201));
            assertThat(end.at("/source/content").asText()).isEmpty();
            assertThat(end.at("/source/nextOffset").isNull()).isTrue();
            var missingBuild = new HashMap<>(args);
            missingBuild.remove("expectedBuildId");
            assertThat(client.callTool(new CallToolRequest(tool, missingBuild)).isError()).isTrue();
            when(gateway.resource(build, resource))
                    .thenReturn(new BuildContracts.ResourceView(build, resource, Map.of(), null));
            assertThat(success(client, tool, args, Map.of()).get("source").isNull()).isTrue();
            when(gateway.resource(build, resource))
                    .thenThrow(
                            new BuildGateway.Failure(
                                    503,
                                    new BuildContracts.ErrorView(
                                            "SOURCE_UNAVAILABLE",
                                            "sealed source is unavailable",
                                            false,
                                            null,
                                            build)));
            var unavailable = client.callTool(new CallToolRequest(tool, args));
            assertThat(unavailable.isError()).isTrue();
            assertThat(
                            JSON.readTree(((TextContent) unavailable.content().getFirst()).text())
                                    .get("code")
                                    .asText())
                    .isEqualTo("SOURCE_UNAVAILABLE");
        }
        verifyNoInteractions(access);
    }

    @Test
    void runsPublishedExamplesThroughAllElevenTools() throws Exception {
        var examples =
                JSON.readTree(new ClassPathResource("contract/mcp/examples.json").getInputStream())
                        .get("examples");
        var items = examples.get(0).at("/result/structuredContent/items");
        var first = items.get(0);
        var env = UUID.fromString(first.get("environmentId").asText());
        var build = UUID.fromString(first.get("activeBuildId").asText());
        var scope =
                new QueryEnvironmentResolver.Scope(
                        env, first.get("name").asText(), build, "Asia/Shanghai");
        when(environments.list())
                .thenReturn(
                        JSON.readerForListOf(QueryEnvironmentResolver.Item.class).readValue(items));
        when(environments.resolve(eq(env), nullable(UUID.class))).thenReturn(scope);
        when(ownership.hasEnvironment(anyString(), eq(env))).thenReturn(true);
        when(ownership.hasBuild(anyString(), eq(build))).thenReturn(true);
        when(ownership.cursorSecret(anyString())).thenReturn(UUID.randomUUID());
        var metric = examples.get(1).at("/result/structuredContent/items/0");
        var id = metric.get("resourceId").asText();
        var name = metric.get("queryName").asText();
        var summary =
                new ResourceSummary(id, name, metric.get("label").asText(), null, "metric", true);
        when(gateway.searchCatalog(eq(build), any()))
                .thenReturn(new CatalogSearchPage(List.of(summary), null));
        when(gateway.resource(build, id))
                .thenReturn(
                        new ResourceView(
                                build,
                                id,
                                Map.of(
                                        "unique_id",
                                        id,
                                        "name",
                                        name,
                                        "resource_type",
                                        "metric",
                                        "type",
                                        "simple",
                                        "type_params",
                                        Map.of("measure", "amount")),
                                null));
        var dimension = examples.get(3).at("/result/structuredContent/dimensions/0");
        var option = JSON.convertValue(dimension, new TypeReference<Map<String, Object>>() {});
        when(access.dimensionChoices(eq(build), any()))
                .thenReturn(new AvailableDimensionsView(build, List.of(name), List.of(option)));
        when(access.check(eq(build), any())).thenAnswer(i -> i.getArgument(1));
        when(policies.resolve(eq(build), any()))
                .thenReturn(new DatasetPolicyContext(build, List.of(), List.of()));
        org.mockito.stubbing.Answer<ResultPage> queryResult =
                i -> {
                    QueryRequest request = i.getArgument(1);
                    int index =
                            switch (request.mode()) {
                                case DIMENSION_VALUES -> 4;
                                case EXPLAIN -> 6;
                                case QUERY -> request.filters() == null ? 5 : 7;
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
        var repository = "https://git.example.test/analytics/metrics.git";
        var production =
                new QueryEnvironmentResolver.Source(
                        env, "生产", repository, "main", build, "a".repeat(40));
        var test =
                new QueryEnvironmentResolver.Source(
                        id(2), "测试", repository, "release/test", id(12), "b".repeat(40));
        when(environments.resolveSource(env, null)).thenReturn(production);
        when(environments.resolveSource(env, build)).thenReturn(production);
        when(environments.resolveSource(id(2), null)).thenReturn(test);
        when(environments.resolveSource(env, id(12))).thenThrow(QueryEnvironmentResolver.changed());
        when(environments.resolveSource(id(3), null))
                .thenThrow(
                        new org.springframework.web.server.ResponseStatusException(
                                org.springframework.http.HttpStatus.CONFLICT));
        when(environments.resolveSource(id(4), null))
                .thenThrow(
                        new org.springframework.web.server.ResponseStatusException(
                                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        // 由普通账号读取共享源码样例，无须声明指标查询授权。
        String sourceResource = "metric.demo.shared";
        when(gateway.resource(build, sourceResource))
                .thenReturn(
                        new BuildContracts.ResourceView(
                                build,
                                sourceResource,
                                Map.of(),
                                new BuildContracts.ResourceSource(
                                        "models/metrics.yml", "metrics:\n  - name: shared\n")));
        try (var client = client("tn_00013")) {
            for (int i = 0; i < examples.size(); i++) {
                var sample = examples.get(i);
                var call = sample.get("call");
                var args =
                        JSON.convertValue(
                                call.get("arguments"), new TypeReference<Map<String, Object>>() {});
                if (i == 8) doThrow(new SecurityException()).when(access).check(eq(build), any());
                if (i == 9)
                    when(environments.resolve(env, build))
                            .thenThrow(QueryEnvironmentResolver.changed());
                if (i == 10) {
                    doReturn(scope).when(environments).resolve(eq(env), nullable(UUID.class));
                    doThrow(QueryEnvironmentResolver.changed())
                            .when(environments)
                            .resolve(env, UUID.fromString("00000000-0000-4000-8000-000000000012"));
                    discoveryFixture(env, build);
                }
                if (i == 15) {
                    when(binding.savedReport(any(), eq(build), eq(3L)))
                            .thenReturn(Optional.empty());
                    var unverified =
                            success(
                                    client,
                                    "get_ontology_topology",
                                    args,
                                    Map.of("objectId", id(41).toString()));
                    assertThat(unverified.findValuesAsText("bindingStatus"))
                            .containsOnly("UNVERIFIED");
                    assertThat(unverified.get("bindingBuildId").isNull()).isTrue();
                }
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
                    var tool =
                            client.listTools().tools().stream()
                                    .filter(t -> t.name().equals(call.get("name").asText()))
                                    .findFirst()
                                    .orElseThrow();
                    assertThat(
                                    io.modelcontextprotocol.json.McpJsonDefaults
                                            .getSchemaValidator()
                                            .validate(
                                                    tool.outputSchema(), actual.structuredContent())
                                            .valid())
                            .as(tool.name())
                            .isTrue();
                }
                if (i == 5) verifyGroupedReceipts(client, args);
            }
        }
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-4000-8000-%012d".formatted(n));
    }

    private static ObjectType object(int n, String name, int asset, List<Property> properties) {
        return new ObjectType(id(n), name, null, id(asset), properties.getFirst().id(), properties);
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

    private void discoveryFixture(UUID env, UUID build) throws Exception {
        var target = new DeploymentKey("sample", env, "main");
        when(grants.ready(build)).thenReturn(true);
        when(grants.members(eq(build), any()))
                .thenReturn(
                        List.of(
                                member(target, 31, "DATASET", "model.sample.orders", "orders", ""),
                                member(
                                        target,
                                        34,
                                        "DATASET",
                                        "model.sample.customers",
                                        "customers",
                                        ""),
                                member(
                                        target,
                                        32,
                                        "DIMENSION",
                                        "semantic_model.sample.orders",
                                        "orders",
                                        "region"),
                                member(
                                        target,
                                        33,
                                        "METRIC",
                                        "metric.sample.revenue",
                                        "revenue",
                                        "")));
        when(gateway.catalog(build))
                .thenReturn(
                        JSON.readTree(
                                """
            [{"resource_type":"metric","unique_id":"metric.sample.sales","name":"sales","label":null,"description":null},
             {"resource_type":"metric","unique_id":"metric.other.sales","name":"sales","label":null,"description":null},
             {"resource_type":"metric","unique_id":"metric.sample.revenue","name":"revenue","label":"销售额","description":null},
             {"resource_type":"model","unique_id":"model.sample.orders","name":"orders","label":"订单","description":null},
             {"resource_type":"semantic_model","unique_id":"semantic_model.sample.orders","name":"orders",
              "depends_on":{"nodes":["model.sample.orders"]},"dimensions":[{"name":"region","label":"区域"}]}]
            """));
        var orders =
                object(
                        41,
                        "订单",
                        31,
                        List.of(
                                new Property(id(51), "下单客户", "buyer_id", null),
                                new Property(id(52), "收货客户", "shipping_id", null)));
        var customers = object(42, "客户", 34, List.of(new Property(id(53), "客户编号", "id", null)));
        var supplier = object(43, "供应商", 35, List.of(new Property(id(54), "供应商编号", "id", null)));
        var relations =
                List.of(
                        new Relation(
                                id(61),
                                "下单客户",
                                null,
                                id(41),
                                id(51),
                                id(42),
                                id(53),
                                Cardinality.MANY_TO_ONE),
                        new Relation(
                                id(62),
                                "收货客户",
                                null,
                                id(41),
                                id(52),
                                id(42),
                                id(53),
                                Cardinality.MANY_TO_ONE),
                        new Relation(
                                id(63),
                                "供货",
                                null,
                                id(41),
                                id(52),
                                id(43),
                                id(54),
                                Cardinality.MANY_TO_ONE));
        when(graph.read(any()))
                .thenReturn(new Topology(3, List.of(orders, customers, supplier), relations));
        when(binding.savedReport(any(), eq(build), eq(3L)))
                .thenReturn(
                        Optional.of(
                                new BindingReport(
                                        build,
                                        3,
                                        List.of(
                                                new Finding(
                                                        "RELATION",
                                                        id(61),
                                                        BindingStatus.COMPATIBLE,
                                                        "OK"),
                                                new Finding(
                                                        "RELATION",
                                                        id(62),
                                                        BindingStatus.NEEDS_REPAIR,
                                                        "TYPE")))));
    }

    @Test
    void discoveryBindsTopThreeAndExecutionRechecksTheReadersGrant() throws Exception {
        var env = id(1);
        var build = id(11);
        var tenant = "tn_00018";
        var scope = new QueryEnvironmentResolver.Scope(env, "生产", build, "Asia/Shanghai");
        var target = new DeploymentKey("sample", env, "main");
        when(environments.resolve(eq(env), nullable(UUID.class))).thenReturn(scope);
        when(ownership.hasEnvironment(tenant, env)).thenReturn(true);
        when(ownership.hasBuild(tenant, build)).thenReturn(true);
        when(ownership.hasBuild(tenant, env, build)).thenReturn(true);
        when(ownership.cursorSecret(tenant)).thenReturn(id(99));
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
        when(gateway.catalog(build))
                .thenReturn(
                        JSON.readTree(
                                """
           [{"resource_type":"metric","unique_id":"metric.sample.net_sales","name":"net_sales","label":"净销售额","description":null}]
           """));
        when(gateway.searchCatalog(eq(build), any()))
                .thenReturn(
                        new CatalogSearchPage(
                                List.of(
                                        new ResourceSummary(
                                                "metric.sample.net_sales",
                                                "net_sales",
                                                "净销售额",
                                                null,
                                                "metric",
                                                true)),
                                null));
        when(gateway.resource(build, "metric.sample.net_sales"))
                .thenReturn(
                        new ResourceView(
                                build,
                                "metric.sample.net_sales",
                                Map.of(
                                        "unique_id",
                                        "metric.sample.net_sales",
                                        "name",
                                        "net_sales",
                                        "resource_type",
                                        "metric",
                                        "type",
                                        "simple"),
                                null));
        var opts = List.of(option("channel", "order_channel"), option("region", "sales_region"));
        when(gateway.availableDimensions(eq(build), any()))
                .thenReturn(new AvailableDimensionsView(build, List.of("net_sales"), opts));
        // 复用真实 AssetAccessService 和 QueryService；仅授权仓储与引擎端口使用测试数据。
        var authorization =
                new AssetAccessService(
                        new DeployedAssets(grants, ownership, gateway), grants, gateway);
        when(access.dimensionChoices(eq(build), any()))
                .thenAnswer(a -> authorization.dimensionChoices(build, a.getArgument(1)));
        when(access.check(eq(build), any()))
                .thenAnswer(a -> authorization.check(build, a.getArgument(1)));
        when(policies.resolve(eq(build), any()))
                .thenReturn(new DatasetPolicyContext(build, List.of(), List.of()));
        org.mockito.stubbing.Answer<ResultPage> queryResult =
                inv -> {
                    QueryRequest body = inv.getArgument(1);
                    var rows =
                            body.mode() == QueryMode.DIMENSION_VALUES
                                    ? List.<List<Object>>of(List.of("EAST"))
                                    : List.<List<Object>>of(List.of("官网", 12));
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
        when(gateway.query(eq(build), any())).thenAnswer(queryResult);
        when(gateway.queryMetrics(eq(build), any(), any())).thenAnswer(queryResult);
        when(graph.read(any())).thenThrow(new IllegalStateException("图库暂不可用"));
        try (var client = client(tenant)) {
            var base =
                    new HashMap<String, Object>(
                            Map.of(
                                    "environmentId",
                                    env.toString(),
                                    "expectedBuildId",
                                    build.toString()));
            var graphError = client.callTool(new CallToolRequest("list_ontology_objects", base));
            assertThat(
                            JSON.readTree(((TextContent) graphError.content().getFirst()).text())
                                    .path("code")
                                    .asText())
                    .isEqualTo("UNAVAILABLE");
            var found =
                    success(
                            client,
                            "search_assets",
                            base,
                            Map.of("assetTypes", List.of("METRIC"), "keyword", "净销售额"));
            var definition =
                    success(
                            client,
                            "get_metric_definition",
                            base,
                            Map.of("resourceId", found.at("/items/0/resourceId").asText()));
            var metrics = List.of(definition.get("queryName").asText());
            var options =
                    success(client, "list_metric_dimensions", base, Map.of("metrics", metrics))
                            .get("dimensions");
            var dim = options.get(0).path("optionId").asText();
            var filter = options.get(1).path("optionId").asText();
            var values =
                    success(
                            client,
                            "list_dimension_values",
                            base,
                            Map.of("metrics", metrics, "dimensionOptionId", filter));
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
                            List.of(
                                    Map.of(
                                            "optionId",
                                            filter,
                                            "operator",
                                            "=",
                                            "value",
                                            values.at("/rows/0/0").asText())),
                            "orderBy",
                            List.of(Map.of("fieldId", metrics.getFirst(), "direction", "DESC")),
                            "limit",
                            3));
            var result = success(client, "query_metrics", request, Map.of());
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
            verify(audit, times(2))
                    .record(any(), eq(build), eq(auditedReader), anyString(), eq("SUCCEEDED"));
            var invalid = new HashMap<>(request);
            invalid.put("groupBy", List.of(Map.of("optionId", channel.assetId().toString())));
            assertForbidden(client, invalid);
            when(grants.members(eq(build), any())).thenReturn(List.of(metric, region));
            assertForbidden(client, request);
            verify(gateway).query(eq(build), any());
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

    private static JsonNode success(
            McpSyncClient client,
            String tool,
            Map<String, Object> base,
            Map<String, Object> extra) {
        var request = new HashMap<>(base);
        request.putAll(extra);
        var result = client.callTool(new CallToolRequest(tool, request));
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

    private void verifyGroupedReceipts(McpSyncClient client, Map<String, Object> args)
            throws Exception {
        var shared = Map.of("optionId", "orders__region");
        var bound =
                Map.of(
                        "name",
                        "region",
                        "bindings",
                        Map.of("revenue", shared, "orders", Map.of("optionId", "ship__region")));
        for (var group : List.of(shared, bound)) {
            var query = new LinkedHashMap<>(args);
            var filter = new LinkedHashMap<String, Object>();
            filter.put("optionId", "orders__region");
            filter.put("operator", "=");
            filter.put("value", null);
            query.put("filters", List.of(filter));
            query.put("groupBy", List.of(group));
            query.put("metrics", List.of("revenue", "orders"));
            query.put("orderBy", List.of(Map.of("fieldId", "revenue", "direction", "DESC")));
            var actual =
                    client.callTool(
                            CallToolRequest.builder("query_metrics").arguments(query).build());
            assertThat(actual.isError()).as(actual.content().toString()).isFalse();
            var result =
                    JSON.readTree(((TextContent) actual.content().getFirst()).text())
                            .get("appliedQuery");
            assertThat(result.get("groupBy")).isEqualTo(JSON.valueToTree(List.of(group)));
            assertThat(result.at("/filters/0/value").isNull()).isTrue();
            assertThat(result.get("orderBy")).isEqualTo(JSON.valueToTree(query.get("orderBy")));
        }
    }

    private String name(McpSyncClient client) {
        var result = client.callTool(CallToolRequest.builder(LIST).arguments(Map.of()).build());
        assertThat(result.isError()).isFalse();
        return JSON.valueToTree(result.structuredContent()).at("/items/0/name").asText();
    }
}
