package com.metricplatform.mcp;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.AssetGrantRepository.*;
import com.metricplatform.environment.AssetOwnership;
import com.metricplatform.ontology.*;
import com.metricplatform.ontology.OntologyContracts.*;
import com.metricplatform.security.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class OntologyDiscoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    final UUID env = UUID.randomUUID(), build = UUID.randomUUID(), user = UUID.randomUUID();
    final QueryEnvironmentResolver.Scope scope =
            new QueryEnvironmentResolver.Scope(env, "生产", build, "Asia/Shanghai");
    final AssetGrantRepository assets = mock(AssetGrantRepository.class);
    final OntologyStore store = mock(OntologyStore.class);
    final DeployedAssets deployed = mock(DeployedAssets.class);
    final BuildGateway gateway = mock(BuildGateway.class);
    final AssetOwnership registry = mock(AssetOwnership.class);
    final OntologyBindingService bindings =
            new OntologyBindingService(deployed, assets, gateway, store);
    final OntologyDiscoveryService service =
            new OntologyDiscoveryService(store, bindings, assets, new TenantAssets(registry));
    final ObjectType orders = obj("订单"), customers = obj("客户"), hidden = obj("供应商");
    final Relation buyer = edge("买家", orders, customers),
            ship = edge("收货人", orders, customers),
            self = edge("上级", orders, orders),
            supplier = edge("供货", orders, hidden);
    final Topology graph =
            new Topology(
                    1, List.of(orders, customers, hidden), List.of(buyer, ship, self, supplier));
    final Scope graphScope = new Scope("tn_test", env);

    static ObjectType obj(String name) {
        var prop = new Property(UUID.randomUUID(), "业务属性", "physical_secret", "string");
        return new ObjectType(
                UUID.randomUUID(), name, null, UUID.randomUUID(), prop.id(), List.of(prop));
    }

    static Relation edge(String name, ObjectType a, ObjectType b) {
        return new Relation(
                UUID.randomUUID(),
                name,
                null,
                a.id(),
                a.primaryPropertyId(),
                b.id(),
                b.primaryPropertyId(),
                Cardinality.MANY_TO_ONE);
    }

    Asset member(ObjectType obj, boolean grant) {
        return new Asset(
                obj.datasetAssetId(),
                user,
                new BuildContracts.DeploymentKey("repo", env, "main"),
                new Entry("DATASET", obj.name(), "", obj.name(), ""),
                grant);
    }

    @BeforeEach
    void setup() {
        var actor =
                new PlatformPrincipal(
                        user,
                        "r",
                        "r",
                        UUID.randomUUID(),
                        1,
                        "tn_test",
                        PlatformPrincipal.Role.READ_ONLY);
        SecurityContextHolder.getContext()
                .setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        when(registry.hasEnvironment("tn_test", env)).thenReturn(true);
        when(registry.cursorSecret("tn_test")).thenReturn(UUID.randomUUID());
        when(assets.ready(build)).thenReturn(true);
        when(assets.members(build, user))
                .thenReturn(
                        List.of(
                                member(orders, true),
                                member(customers, true),
                                member(hidden, false)));
        when(store.read(graphScope)).thenReturn(graph);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void cropsBothEndpointsBeforeLookupAndReturnsRoleIdentity() {
        var list = JSON.valueToTree(service.listObjects(scope, null, null, 20, null));
        assertThat(list.findValuesAsText("name")).containsExactlyInAnyOrder("订单", "客户");
        var both =
                JSON.valueToTree(service.topology(scope, 1, customers.id(), orders.id(), 20, null));
        assertThat(both.findValuesAsText("relationId"))
                .containsExactlyInAnyOrder(buyer.id().toString(), ship.id().toString());
        assertThat(both.findValuesAsText("bindingStatus")).containsOnly("UNVERIFIED");
        assertThat(both.toString()).doesNotContain("physical_secret", "供应商");
        assertThat(
                        JSON.valueToTree(service.topology(scope, 1, orders.id(), null, 20, null))
                                .get("items")
                                .size())
                .isEqualTo(3);
        assertThat(
                        JSON.valueToTree(
                                        service.topology(
                                                scope, 1, customers.id(), customers.id(), 20, null))
                                .get("items")
                                .isEmpty())
                .isTrue();
        for (var id : List.of(hidden.id(), UUID.randomUUID()))
            assertThatThrownBy(() -> service.topology(scope, 1, id, null, 20, null))
                    .isInstanceOf(NoSuchElementException.class);
        verifyNoInteractions(gateway, deployed);
        verify(store, never()).beginObservation(any());
        verify(store, never()).saveReport(any(), any());
        verify(store, never()).saveObservedReport(any(), any(), any());
    }

    @Test
    void rechecksRevisionAndReadsOnlyMatchingEvidence() {
        when(store.readReport(graphScope, build, 1))
                .thenReturn(
                        Optional.of(
                                new BindingReport(
                                        build,
                                        1,
                                        List.of(
                                                new Finding(
                                                        "RELATION",
                                                        buyer.id(),
                                                        BindingStatus.COMPATIBLE,
                                                        "OK"),
                                                new Finding(
                                                        "RELATION",
                                                        ship.id(),
                                                        BindingStatus.NEEDS_REPAIR,
                                                        "TYPE"),
                                                new Finding(
                                                        "RELATION",
                                                        supplier.id(),
                                                        BindingStatus.UNVERIFIED,
                                                        "METADATA_TIMEOUT")))));
        var out =
                JSON.valueToTree(service.topology(scope, 1, orders.id(), customers.id(), 20, null));
        assertThat(out.findValuesAsText("bindingStatus"))
                .containsExactlyInAnyOrder("COMPATIBLE", "NEEDS_REPAIR");
        assertThat(out.get("bindingBuildId").asText()).isEqualTo(build.toString());
        var empty =
                JSON.valueToTree(
                        service.topology(scope, 1, customers.id(), customers.id(), 20, null));
        assertThat(empty.get("bindingBuildId").isNull()).isTrue();
        when(store.read(graphScope)).thenReturn(graph, new Topology(2, List.of(), List.of()));
        assertThatThrownBy(() -> service.listObjects(scope, 1L, null, 20, null))
                .isInstanceOf(OntologyDiscoveryService.RevisionChanged.class);
    }

    @Test
    void replayAndRevocationUseCurrentScope() {
        var first = service.listObjects(scope, null, null, 1, null);
        String cursor = (String) first.get("nextCursor");
        assertThat(cursor).isNotNull();
        when(assets.members(build, user)).thenReturn(List.of());
        assertThat(
                        JSON.valueToTree(service.listObjects(scope, 1L, null, 1, cursor))
                                .get("items")
                                .isEmpty())
                .isTrue();
        assertThatThrownBy(() -> service.listObjects(scope, 1L, "changed", 1, cursor))
                .isInstanceOf(IllegalArgumentException.class);
        when(store.read(graphScope)).thenReturn(new Topology(2, List.of(), List.of()));
        assertThatThrownBy(() -> service.listObjects(scope, 1L, null, 1, cursor))
                .isInstanceOf(OntologyDiscoveryService.RevisionChanged.class);
    }

    @Test
    void cursorCannotCrossAnotherEnvironmentOrBuildWithTheSameRevision() {
        var first = service.listObjects(scope, 1L, null, 1, null);
        var cursor = (String) first.get("nextCursor");
        UUID otherEnv = UUID.randomUUID(), otherBuild = UUID.randomUUID();
        when(registry.hasEnvironment("tn_test", otherEnv)).thenReturn(true);
        when(assets.ready(otherBuild)).thenReturn(true);
        when(store.read(new Scope("tn_test", otherEnv))).thenReturn(graph);
        for (var changed :
                List.of(
                        new QueryEnvironmentResolver.Scope(otherEnv, "乙", build, "Asia/Shanghai"),
                        new QueryEnvironmentResolver.Scope(
                                env, "甲", otherBuild, "Asia/Shanghai"))) {
            assertThatThrownBy(() -> service.listObjects(changed, 1L, null, 1, cursor))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
