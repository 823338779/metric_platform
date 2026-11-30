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
            empty = UUID.randomUUID(),
            broken = UUID.randomUUID(),
            build = UUID.randomUUID();
    private final DeploymentKey target = new DeploymentKey("repo", ready, "main");

    private EnvironmentView environment(UUID id) {
        return new EnvironmentView(id, id.toString(), 1, null);
    }

    private static final String REPOSITORY = "https://git.example.test/team/model.git";
    private static final String BRANCH = "release/test", TENANT = "tn_00021";
    private static final String SHA = "a".repeat(40), OTHER_SHA = "b".repeat(40);
    private final DeploymentKey sourceKey = new DeploymentKey(REPOSITORY, ready, BRANCH);
    private final AssetOwnership ownership = mock(AssetOwnership.class);
    private final QueryEnvironmentResolver sources =
            new QueryEnvironmentResolver(
                    environments, assets, new DeployedAssets(assets, ownership, gateway), gateway);

    private DeploymentTargetView pointer(DeploymentKey key, UUID active, String sha, long version) {
        return new DeploymentTargetView(
                key.repository(),
                key.environmentId(),
                key.branchName(),
                version,
                2,
                active,
                sha,
                new DeploymentAttemptView(
                        key.repository(),
                        key.environmentId(),
                        key.branchName(),
                        2,
                        empty,
                        DeploymentStatus.FAILED,
                        null,
                        null,
                        null),
                OTHER_SHA,
                null,
                null);
    }

    private BuildView sourceFixture() {
        when(environments.get(ready)).thenReturn(environment(ready));
        when(assets.targets()).thenReturn(List.of(sourceKey));
        when(ownership.hasBuild(TENANT, ready, build)).thenReturn(true);
        when(gateway.current(sourceKey)).thenReturn(pointer(sourceKey, build, SHA, 0));
        var view = mock(BuildView.class, RETURNS_DEEP_STUBS);
        when(view.buildId()).thenReturn(build);
        when(view.repository()).thenReturn(REPOSITORY);
        when(view.branchName()).thenReturn(BRANCH);
        when(view.requestedCommitSha()).thenReturn(OTHER_SHA);
        when(view.commitSha()).thenReturn(SHA);
        when(view.execution().environmentId()).thenReturn(ready);
        when(view.execution().businessTimezone()).thenReturn("Asia/Shanghai");
        when(view.catalogAvailable()).thenReturn(true);
        when(gateway.getBuild(build)).thenReturn(view);
        return view;
    }

    @Test
    void readsOnlyTheOwnedActiveCommitAndRechecksAllCandidates() {
        sourceFixture();
        var historical = new DeploymentKey(REPOSITORY, ready, "previous");
        when(assets.targets()).thenReturn(List.of(historical, sourceKey));
        when(gateway.current(historical)).thenReturn(pointer(historical, null, null, 3));
        try (var ignored = TenantScope.open(TENANT)) {
            assertThat(sources.resolveSource(ready, null))
                    .isEqualTo(
                            new QueryEnvironmentResolver.Source(
                                    ready, ready.toString(), REPOSITORY, BRANCH, build, SHA));
            verify(gateway, times(2)).current(historical);
            verify(gateway, times(2)).current(sourceKey);
            verify(gateway).getBuild(build);
            verifyNoMoreInteractions(gateway);
        }
    }

    @Test
    void differentiatesUndeployedWithdrawnAndReplacedBuilds() {
        sourceFixture();
        var none = pointer(sourceKey, null, null, 2);
        when(gateway.current(sourceKey)).thenReturn(none);
        try (var ignored = TenantScope.open(TENANT)) {
            sourceFailure(null, 409);
            sourceFailure(build, 410);
            var original = pointer(sourceKey, build, SHA, 3);
            var replacement = UUID.randomUUID();
            when(ownership.hasBuild(TENANT, ready, replacement)).thenReturn(true);
            when(gateway.current(sourceKey))
                    .thenReturn(original, pointer(sourceKey, replacement, SHA, 4));
            sourceFailure(null, 410);
            when(gateway.current(sourceKey))
                    .thenReturn(original, pointer(sourceKey, build, SHA, 5));
            sourceFailure(build, 410);
            when(gateway.current(sourceKey)).thenReturn(original, none);
            sourceFailure(build, 410);
            when(gateway.current(sourceKey)).thenReturn(original);
            sourceFailure(replacement, 410);
        }
    }

    @Test
    void rejectsAnOrphanCommitAndAMutatedCommitAtTheSamePointerVersion() {
        sourceFixture();
        try (var ignored = TenantScope.open(TENANT)) {
            when(gateway.current(sourceKey)).thenReturn(pointer(sourceKey, null, SHA, 1));
            sourceFailure(null, 503);
            when(gateway.current(sourceKey))
                    .thenReturn(
                            pointer(sourceKey, build, SHA, 3),
                            pointer(sourceKey, build, OTHER_SHA, 3));
            sourceFailure(null, 503);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "refs/heads/main",
                "two names",
                "bad..ref",
                "bad/.ref",
                "team/broken.lock",
                "team//branch",
                "-option"
            })
    void rejectsBranchesThatAreNotShortGitBranchNames(String name) {
        var view = sourceFixture();
        var key = new DeploymentKey(REPOSITORY, ready, name);
        when(assets.targets()).thenReturn(List.of(key));
        when(gateway.current(key)).thenReturn(pointer(key, build, SHA, 0));
        when(view.branchName()).thenReturn(name);
        try (var ignored = TenantScope.open(TENANT)) {
            sourceFailure(null, 503);
        }
    }

    @Test
    void catchesAnotherActiveTargetRegisteredBetweenTheTwoReads() {
        sourceFixture();
        var other = new DeploymentKey(REPOSITORY, ready, "other");
        when(assets.targets()).thenReturn(List.of(sourceKey), List.of(sourceKey, other));
        when(gateway.current(other)).thenReturn(pointer(other, build, SHA, 0));
        try (var ignored = TenantScope.open(TENANT)) {
            sourceFailure(null, 503);
        }
    }

    @Test
    void hidesUnownedBuildAndPreservesInvisibleEnvironment() {
        sourceFixture();
        when(ownership.hasBuild(TENANT, ready, build)).thenReturn(false);
        when(environments.get(broken)).thenThrow(new NoSuchElementException());
        try (var ignored = TenantScope.open(TENANT)) {
            sourceFailure(null, 503);
            verify(gateway, never()).getBuild(any());
            assertThatThrownBy(() -> sources.resolveSource(broken, null))
                    .isInstanceOf(NoSuchElementException.class);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "repository",
                "branch",
                "environment",
                "build",
                "shortSha",
                "upperSha",
                "differentSha",
                "absentSha",
                "credentials",
                "queryToken",
                "pointerKey"
            })
    void rejectsUnverifiableSourceMetadata(String mismatch) {
        var view = sourceFixture();
        switch (mismatch) {
            case "repository" -> when(view.repository()).thenReturn(REPOSITORY + "2");
            case "branch" -> when(view.branchName()).thenReturn("other");
            case "environment" -> when(view.execution().environmentId()).thenReturn(empty);
            case "build" -> when(view.buildId()).thenReturn(UUID.randomUUID());
            case "differentSha" -> when(view.commitSha()).thenReturn(OTHER_SHA);
            case "absentSha", "upperSha", "shortSha" -> {
                String sha =
                        switch (mismatch) {
                            case "upperSha" -> SHA.toUpperCase(Locale.ROOT);
                            case "shortSha" -> SHA.substring(0, 8);
                            default -> null;
                        };
                when(view.commitSha()).thenReturn(sha);
                when(gateway.current(sourceKey)).thenReturn(pointer(sourceKey, build, sha, 0));
            }
            case "credentials", "queryToken" -> {
                String repo =
                        mismatch.equals("credentials")
                                ? "https://user:secret@git.example.test/x.git"
                                : REPOSITORY + "?token=secret";
                var key = new DeploymentKey(repo, ready, BRANCH);
                when(assets.targets()).thenReturn(List.of(key));
                when(gateway.current(key)).thenReturn(pointer(key, build, SHA, 0));
                when(view.repository()).thenReturn(repo);
            }
            case "pointerKey" ->
                    when(gateway.current(sourceKey))
                            .thenReturn(
                                    pointer(
                                            new DeploymentKey(REPOSITORY, empty, BRANCH),
                                            build,
                                            SHA,
                                            0));
        }
        try (var ignored = TenantScope.open(TENANT)) {
            sourceFailure(null, 503);
        }
    }

    private void sourceFailure(UUID expected, int status) {
        assertThatThrownBy(() -> sources.resolveSource(ready, expected))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(status));
    }

    @Test
    void listsPartialAvailability() {
        var failed = new DeploymentKey("repo", broken, "main");
        when(environments.list())
                .thenReturn(
                        new EnvironmentPage(
                                List.of(
                                        environment(ready),
                                        environment(empty),
                                        environment(broken))));
        when(assets.targets()).thenReturn(List.of(target, failed));
        when(deployed.queryPointer(failed)).thenThrow(new IllegalStateException());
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
        assertThat(resolver.list())
                .extracting(QueryEnvironmentResolver.Item::state)
                .containsExactly("READY", "UNDEPLOYED", "UNAVAILABLE");
        assertThat(resolver.list())
                .extracting(QueryEnvironmentResolver.Item::activeBuildId)
                .containsExactly(build, null, null);
    }

    @Test
    void marksUnverifiedBuildOwnershipUnavailableWithoutDisclosingBuild() {
        var ownership = mock(AssetOwnership.class);
        var live = new DeployedAssets(assets, ownership, gateway);
        var resolver = new QueryEnvironmentResolver(environments, assets, live, gateway);
        when(environments.list()).thenReturn(new EnvironmentPage(List.of(environment(ready))));
        when(assets.targets()).thenReturn(List.of(target));
        var pointer = mock(DeploymentTargetView.class);
        when(pointer.environmentId()).thenReturn(ready);
        when(pointer.repository()).thenReturn(target.repository());
        when(pointer.branchName()).thenReturn(target.branchName());
        when(pointer.activeBuildId()).thenReturn(build);
        when(gateway.current(target)).thenReturn(pointer);
        try (var ignored = TenantScope.open("tn_00021")) {
            assertThat(resolver.list())
                    .containsExactly(
                            new QueryEnvironmentResolver.Item(
                                    ready, ready.toString(), "UNAVAILABLE", null));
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
