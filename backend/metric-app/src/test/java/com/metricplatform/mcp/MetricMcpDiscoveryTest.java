package com.metricplatform.mcp;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.QueryEnvironmentResolver.Scope;
import com.metricplatform.environment.AssetOwnership;
import com.metricplatform.query.QueryService;
import com.metricplatform.security.PlatformPrincipal;
import com.metricplatform.security.TenantAssets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

class MetricMcpDiscoveryTest {
    private static final String READ_RESOURCE_SOURCE = "read_resource_source",
            SOURCE_RESOURCE = "metric.demo.shared";
    private static final String SOURCE_PATH = "models/metrics.yml",
            SOURCE_CONTENT = "度🌱".repeat(1600) + "\r\n其他指标";
    final QueryEnvironmentResolver environments = mock(QueryEnvironmentResolver.class);
    final BuildGateway gateway = mock(BuildGateway.class);
    final AssetAccessService access = mock(AssetAccessService.class);
    final TenantAssets ownership = mock(TenantAssets.class);
    final MetricMcpTools tools =
            new MetricMcpTools(
                    environments,
                    ownership,
                    gateway,
                    access,
                    mock(QueryService.class),
                    mock(AssetDiscoveryService.class),
                    mock(com.metricplatform.ontology.OntologyDiscoveryService.class));
    final UUID env = UUID.randomUUID(), build = UUID.randomUUID();
    final Scope scope = new Scope(env, "生产", build, "Asia/Shanghai");
    final Map<String, Object> args =
            new HashMap<>(
                    Map.of("environmentId", env.toString(), "expectedBuildId", build.toString()));
    static final ObjectMapper JSON = new ObjectMapper();

    @BeforeEach
    void prepare() {
        when(environments.resolve(env, build)).thenReturn(scope);
    }

    @Test
    void sourceCallsAllowFirstReadBeforeTheBusinessBuildGuard() {
        var source =
                new QueryEnvironmentResolver.Source(
                        env,
                        "生产",
                        "https://git.example.test/project.git",
                        "main",
                        build,
                        "a".repeat(64));
        when(environments.resolveSource(eq(env), nullable(UUID.class))).thenReturn(source);
        assertThat(
                        tools.call(
                                "get_query_environment_source",
                                Map.of("environmentId", env.toString())))
                .isEqualTo(source);
        assertThat(tools.call("get_query_environment_source", args)).isEqualTo(source);
        verify(environments).resolveSource(env, null);
        verify(environments).resolveSource(env, build);
        verify(environments, never()).resolve(any(), nullable(UUID.class));
        verifyNoInteractions(gateway, access, ownership);
    }

    @Test
    void readsSourceInPagesWithoutQueryGrant() {
        // 共享源码原样返回，且不会进入查询授权或目录发现路径。
        args.put("resourceId", SOURCE_RESOURCE);
        when(gateway.resource(build, SOURCE_RESOURCE))
                .thenReturn(
                        new ResourceView(
                                build,
                                SOURCE_RESOURCE,
                                Map.of(),
                                new ResourceSource(SOURCE_PATH, SOURCE_CONTENT)));
        var first = JSON.valueToTree(tools.call(READ_RESOURCE_SOURCE, args));
        String content = first.at("/source/content").asText();
        assertThat(first.at("/source/path").asText()).isEqualTo(SOURCE_PATH);
        assertThat(content.codePointCount(0, content.length())).isEqualTo(3200);
        assertThat(first.at("/source/nextOffset").intValue()).isEqualTo(3200);
        args.put("offset", 3200);
        var last = JSON.valueToTree(tools.call(READ_RESOURCE_SOURCE, args));
        assertThat(content + last.at("/source/content").asText()).isEqualTo(SOURCE_CONTENT);
        assertThat(last.at("/source/nextOffset").isNull()).isTrue();
        args.put("offset", Integer.MAX_VALUE);
        assertThatThrownBy(() -> tools.call(READ_RESOURCE_SOURCE, args))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(access, ownership);
    }

    @Test
    void rejectsSourceFromAnotherTenantOrBuild() {
        args.put("resourceId", SOURCE_RESOURCE);
        when(environments.resolve(env, build)).thenThrow(new NoSuchElementException());
        assertThatThrownBy(() -> tools.call(READ_RESOURCE_SOURCE, args))
                .isInstanceOf(NoSuchElementException.class);
        verifyNoInteractions(gateway);

        doReturn(scope).when(environments).resolve(env, build);
        when(gateway.resource(build, SOURCE_RESOURCE))
                .thenReturn(
                        new ResourceView(
                                UUID.randomUUID(),
                                SOURCE_RESOURCE,
                                Map.of(),
                                new ResourceSource(SOURCE_PATH, SOURCE_CONTENT)));
        assertThat(
                        MetricMcpServer.problem(
                                        catchThrowableOfType(
                                                () -> tools.call(READ_RESOURCE_SOURCE, args),
                                                ResponseStatusException.class))
                                .code())
                .isEqualTo("DEPLOYMENT_CHANGED");

        when(gateway.resource(build, SOURCE_RESOURCE))
                .thenReturn(new ResourceView(build, SOURCE_RESOURCE, Map.of(), null));
        when(environments.resolve(env, build))
                .thenReturn(scope)
                .thenThrow(QueryEnvironmentResolver.changed());
        assertThatThrownBy(() -> tools.call(READ_RESOURCE_SOURCE, args))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(access);
    }

    @Test
    void resolvesExactDefinitionWithoutConflatingDuplicates() {
        String id = "metric.sample.sales";
        args.put("resourceId", id);
        when(gateway.searchCatalog(build, new CatalogSearch(null, id, "metric", null, 1)))
                .thenReturn(
                        new CatalogSearchPage(
                                List.of(
                                        new ResourceSummary(
                                                id, "sales", null, null, "metric", false)),
                                null));
        when(gateway.resource(build, id))
                .thenReturn(
                        new ResourceView(
                                build,
                                id,
                                Map.of(
                                        "unique_id",
                                        id,
                                        "name",
                                        "sales",
                                        "resource_type",
                                        "metric",
                                        "type",
                                        "ratio",
                                        "type_params",
                                        Map.of("numerator", "sales_a", "denominator", "sales_b"),
                                        "filter",
                                        Map.of("where_sql_template", "active = 1")),
                                null));
        var result = JSON.valueToTree(tools.call("get_metric_definition", args));
        assertThat(result.get("queryNameUnique").booleanValue()).isFalse();
        assertThat(result.get("unit").isNull()).isTrue();
        assertThat(result.at("/definition/numerator").textValue()).isEqualTo("sales_a");
        assertThat(result.at("/definition/filter/where_sql_template").textValue())
                .isEqualTo("active = 1");
    }

    @Test
    void refusesCursorFromRetiredBuild() {
        args.put("keyword", "sales");
        args.put("cursor", "opaque");
        when(environments.resolve(env, build)).thenThrow(QueryEnvironmentResolver.changed());
        assertThatThrownBy(() -> tools.call("search_metrics", args))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(gateway);
    }

    @Test
    void cursorCannotBeReplayedWithAnotherKeywordOrCurrentBuild() {
        var registry = mock(AssetOwnership.class);
        var tenant = "tn_00021";
        var actor =
                new PlatformPrincipal(
                        UUID.randomUUID(),
                        "qa",
                        "qa",
                        UUID.randomUUID(),
                        1,
                        tenant,
                        PlatformPrincipal.Role.READ_ONLY);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
        try {
            when(registry.hasEnvironment(tenant, env)).thenReturn(true);
            when(registry.cursorSecret(tenant)).thenReturn(UUID.randomUUID());
            var subject =
                    new MetricMcpTools(
                            environments,
                            new TenantAssets(registry),
                            gateway,
                            access,
                            mock(QueryService.class),
                            mock(AssetDiscoveryService.class),
                            mock(com.metricplatform.ontology.OntologyDiscoveryService.class));
            var item =
                    new ResourceSummary("metric.test.sales", "sales", null, null, "metric", null);
            when(gateway.searchCatalog(build, new CatalogSearch("sales", null, "metric", null, 20)))
                    .thenReturn(new CatalogSearchPage(List.of(item), "cursor"));
            args.put("keyword", "sales");
            var response = JSON.valueToTree(subject.call("search_metrics", args));
            args.put("cursor", response.get("nextCursor").asText());
            args.put("keyword", "orders");
            assertThatThrownBy(() -> subject.call("search_metrics", args))
                    .isInstanceOf(IllegalArgumentException.class);
            var newer = UUID.randomUUID();
            when(environments.resolve(env, newer))
                    .thenReturn(new Scope(env, "生产", newer, "Asia/Shanghai"));
            args.put("keyword", "sales");
            args.put("expectedBuildId", newer.toString());
            assertThatThrownBy(() -> subject.call("search_metrics", args))
                    .isInstanceOf(IllegalArgumentException.class);
            verify(gateway, times(1)).searchCatalog(any(), any());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void preservesCommonDimensionPermissions() {
        var metrics = List.of("sales", "orders");
        args.put("metrics", metrics);
        var option =
                Map.<String, Object>of(
                        "optionId",
                        "customer__region",
                        "name",
                        "region",
                        "semanticModelName",
                        "customer",
                        "displayName",
                        "区域",
                        "dimensionType",
                        "categorical",
                        "operators",
                        List.of("="),
                        "granularities",
                        List.of(),
                        "granted",
                        false);
        when(access.dimensionChoices(build, new AvailableDimensionsRequest(metrics)))
                .thenReturn(new AvailableDimensionsView(build, metrics, List.of(option)));
        assertThat(JSON.valueToTree(tools.call("list_metric_dimensions", args)).get("dimensions"))
                .isEqualTo(JSON.valueToTree(List.of(option)));
    }
}
