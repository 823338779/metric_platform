package com.metricplatform.mcp;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.AssetGrantRepository.*;
import com.metricplatform.environment.AssetOwnership;
import com.metricplatform.security.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class AssetDiscoveryTest {
    static final ObjectMapper JSON = new ObjectMapper();
    final UUID env = UUID.randomUUID(), build = UUID.randomUUID(), reader = UUID.randomUUID();
    final QueryEnvironmentResolver.Scope scope =
            new QueryEnvironmentResolver.Scope(env, "测试", build, "Asia/Shanghai");
    final AssetGrantRepository grants = mock(AssetGrantRepository.class);
    final BuildGateway gateway = mock(BuildGateway.class);
    final AssetOwnership registry = mock(AssetOwnership.class);
    final TenantAssets pages = new TenantAssets(registry);
    final AssetDiscoveryService service = new AssetDiscoveryService(grants, gateway, pages);

    Asset member(String type, String id, String model, String dim, boolean granted) {
        return new Asset(
                UUID.randomUUID(),
                reader,
                new BuildContracts.DeploymentKey("repo", env, "main"),
                new Entry(type, id, dim, model, ""),
                granted);
    }

    void login(UUID id) {
        var actor =
                new PlatformPrincipal(
                        id,
                        "reader",
                        "用户",
                        UUID.randomUUID(),
                        1,
                        "tn_test",
                        PlatformPrincipal.Role.READ_ONLY);
        SecurityContextHolder.getContext()
                .setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @BeforeEach
    void setup() throws Exception {
        login(reader);
        when(registry.hasEnvironment(anyString(), eq(env))).thenReturn(true);
        when(registry.cursorSecret(anyString())).thenReturn(UUID.randomUUID());
        when(gateway.searchCatalog(eq(build), any()))
                .thenReturn(new BuildContracts.CatalogSearchPage(List.of(), null));
        when(grants.ready(build)).thenReturn(true);
        when(gateway.catalog(build))
                .thenReturn(
                        JSON.readTree(
                                """
           [{"resource_type":"metric","unique_id":"metric.a.sales","name":"sales","label":"销售额"},
            {"resource_type":"metric","unique_id":"metric.b.sales","name":"sales"},
            {"resource_type":"model","unique_id":"model.a.orders","name":"orders"},
            {"resource_type":"semantic_model","unique_id":"semantic_model.a.customers","name":"customers","dimensions":[{"name":"region"}]},
            {"resource_type":"semantic_model","unique_id":"semantic_model.b.orders","name":"ship","dimensions":[{"name":"region"}]},
            {"resource_type":"semantic_model","unique_id":"semantic_model.c.orders","name":"bill","dimensions":[{"name":"region"}]},
            {"resource_type":"semantic_model","unique_id":"semantic_model.a.orders","name":"orders","dimensions":[{"name":"region","label":"区域"}]}]
           """));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void joinsAllNativeNodesBeforeFiltering() {
        var allowed = member("METRIC", "metric.a.sales", "sales", "", true);
        var dim = member("DIMENSION", "semantic_model.a.orders", "orders", "region", true);
        var dim2 = member("DIMENSION", "semantic_model.a.customers", "customers", "region", false);
        when(grants.members(build, reader)).thenReturn(List.of(allowed, dim, dim2));
        var all = JSON.valueToTree(service.search(scope, null, "  ", "ALL", 20, null));
        assertThat(all.get("items").size()).isEqualTo(5);
        assertThat(all.findValuesAsText("assetType")).contains("METRIC", "DATASET", "DIMENSION");
        assertThat(all.findValuesAsText("semanticModelName"))
                .containsExactly("customers", "orders");
        var hit =
                JSON.valueToTree(service.search(scope, List.of("METRIC"), "销售额", "ALL", 20, null));
        assertThat(hit.at("/items/0/queryNameUnique").asBoolean()).isFalse();
        assertThat(hit.at("/items/0/description").isNull()).isTrue();
        assertThat(service.search(scope, List.of("METRIC"), null, "QUERYABLE", 20, null).items())
                .isEmpty();
        assertThat(service.search(scope, null, "translated", null, 20, null).items()).isEmpty();
    }

    @Test
    void cursorTracksLastDisplayedKeyAndCurrentGrants() {
        var a = member("DIMENSION", "semantic_model.a.orders", "orders", "region", true);
        var b = member("DIMENSION", "semantic_model.b.orders", "ship", "region", true);
        var c = member("DIMENSION", "semantic_model.c.orders", "bill", "region", true);
        when(grants.members(build, reader)).thenReturn(List.of(a, b, c), List.of(c));
        var types = List.of("DIMENSION");
        var first = service.search(scope, types, null, "QUERYABLE", 1, null);
        var next = service.search(scope, types, " ", "QUERYABLE", 1, first.nextCursor());
        assertThat(JSON.valueToTree(next.items()).get(0).get("assetId").asText())
                .isEqualTo(c.assetId().toString());
        assertThat(next.nextCursor()).isNull();
        assertThatThrownBy(
                        () ->
                                service.search(
                                        scope,
                                        types,
                                        "changed",
                                        "QUERYABLE",
                                        1,
                                        first.nextCursor()))
                .isInstanceOf(IllegalArgumentException.class);
        login(UUID.randomUUID());
        assertThatThrownBy(
                        () ->
                                service.search(
                                        scope, types, null, "QUERYABLE", 1, first.nextCursor()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsLabelsFromBulkNativeSummariesAndReportsPermissionFailures() {
        when(gateway.searchCatalog(
                        eq(build),
                        eq(new BuildContracts.CatalogSearch("metric.", null, "metric", null, 200))))
                .thenReturn(
                        new BuildContracts.CatalogSearchPage(
                                List.of(
                                        new BuildContracts.ResourceSummary(
                                                "metric.b.sales",
                                                "sales",
                                                "销售总额",
                                                "税前",
                                                "metric",
                                                null)),
                                null));
        var found = service.search(scope, List.of("METRIC"), "税前", null, 20, null);
        assertThat(found.items()).hasSize(1);
        assertThat(found.items().getFirst())
                .containsEntry("label", "销售总额")
                .containsEntry("queryNameUnique", false)
                .containsEntry("granted", false)
                .containsEntry("assetId", null);
        when(grants.members(build, reader)).thenThrow(new IllegalStateException("授权库暂不可用"));
        assertThatThrownBy(() -> service.search(scope, List.of("METRIC"), null, null, 20, null))
                .isInstanceOf(IllegalStateException.class);
    }
}
