package com.metricplatform.catalog;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.environment.AssetOwnership;
import com.metricplatform.environment.EnvironmentContracts.*;
import com.metricplatform.environment.EnvironmentService;
import com.metricplatform.identity.TenantScope;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class QueryEnvironmentResolverTest {
    final EnvironmentService environments = mock(EnvironmentService.class);
    final DeployedAssets deployed = mock(DeployedAssets.class);
    final AssetGrantRepository assets = mock(AssetGrantRepository.class);
    final BuildGateway gateway = mock(BuildGateway.class);
    final QueryEnvironmentResolver resolver =
            new QueryEnvironmentResolver(environments, assets, deployed, gateway);
    private final UUID ready = UUID.randomUUID(),
            broken = UUID.randomUUID(),
            build = UUID.randomUUID();
    private final DeploymentKey target = new DeploymentKey("repo", ready, "main");

    private EnvironmentView environment(UUID id) {
        return new EnvironmentView(id, id.toString(), 1, null);
    }

    private static final String SHA = "a".repeat(40);

    @Test
    void resolvesTheExpectedBuildInTheRequestedEnvironment() {
        when(environments.get(ready)).thenReturn(environment(ready));
        when(assets.targets()).thenReturn(List.of(target));
        when(deployed.queryPointer(target))
                .thenReturn(new DeployedAssets.ActivePointer(build, 0, SHA));
        var view = mock(BuildView.class, RETURNS_DEEP_STUBS);
        when(view.buildId()).thenReturn(build);
        when(view.repository()).thenReturn(target.repository());
        when(view.branchName()).thenReturn(target.branchName());
        when(view.execution().environmentId()).thenReturn(ready);
        when(view.execution().businessTimezone()).thenReturn("Asia/Shanghai");
        when(view.catalogAvailable()).thenReturn(true);
        when(gateway.getBuild(build)).thenReturn(view);
        var first = resolver.resolve(ready, null);
        assertThat(first)
                .isEqualTo(
                        new QueryEnvironmentResolver.Scope(
                                ready, ready.toString(), build, "Asia/Shanghai"));
        assertThat(resolver.resolve(ready, first.buildId())).isEqualTo(first);
    }

    @Test
    void missingDeploymentDistinguishesFirstQueryFromPinnedQuery() {
        when(environments.get(ready)).thenReturn(environment(ready));
        when(assets.targets()).thenReturn(List.of());
        assertThatThrownBy(() -> resolver.resolve(ready, null))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThatThrownBy(() -> resolver.resolve(ready, build))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(410));
        verifyNoInteractions(gateway);
    }

    @Test
    void rejectsUnverifiedBuildOwnershipBeforeReadingBuild() {
        var ownership = mock(AssetOwnership.class);
        var live = new DeployedAssets(assets, ownership, gateway);
        var resolver = new QueryEnvironmentResolver(environments, assets, live, gateway);
        when(environments.get(ready)).thenReturn(environment(ready));
        when(assets.targets()).thenReturn(List.of(target));
        var pointer = mock(DeploymentTargetView.class);
        when(pointer.environmentId()).thenReturn(ready);
        when(pointer.repository()).thenReturn(target.repository());
        when(pointer.branchName()).thenReturn(target.branchName());
        when(pointer.activeBuildId()).thenReturn(build);
        when(gateway.current(target)).thenReturn(pointer);
        try (var ignored = TenantScope.open("tn_00021")) {
            assertThatThrownBy(() -> resolver.resolve(ready, build))
                    .isInstanceOf(IllegalStateException.class);
            verify(ownership).hasBuild("tn_00021", ready, build);
            verify(gateway, never()).getBuild(any());
        }
    }

    @Test
    void rejectsConflictingTargetsAndForeignBuilds() {
        when(environments.get(ready)).thenReturn(environment(ready));
        var duplicate = new DeploymentKey("repo", ready, "old");
        when(assets.targets()).thenReturn(List.of(target, duplicate));
        when(deployed.queryPointer(target))
                .thenReturn(new DeployedAssets.ActivePointer(build, 0, SHA));
        when(deployed.queryPointer(duplicate))
                .thenReturn(new DeployedAssets.ActivePointer(UUID.randomUUID(), 0, SHA));
        assertThatThrownBy(() -> resolver.resolve(ready, build))
                .isInstanceOf(ResponseStatusException.class);
        when(deployed.queryPointer(duplicate)).thenReturn(null);
        assertThatThrownBy(() -> resolver.resolve(ready, UUID.randomUUID()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(410));
        when(environments.get(broken)).thenThrow(new NoSuchElementException());
        assertThatThrownBy(() -> resolver.resolve(broken, build))
                .isInstanceOf(NoSuchElementException.class);
        verifyNoInteractions(gateway);
    }
}
