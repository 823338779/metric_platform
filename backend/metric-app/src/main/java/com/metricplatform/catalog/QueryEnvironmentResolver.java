package com.metricplatform.catalog;

import com.metricplatform.catalog.BuildContracts.BuildView;
import com.metricplatform.catalog.BuildContracts.DeploymentKey;
import com.metricplatform.catalog.DeployedAssets.ActivePointer;
import com.metricplatform.environment.EnvironmentContracts.EnvironmentView;
import com.metricplatform.environment.EnvironmentService;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 从租户登记的目标和上游部署指针解析环境，时区固定到构建快照。 */
@Service
@RequiredArgsConstructor
public class QueryEnvironmentResolver {
    private static final String READY = "READY",
            UNDEPLOYED = "UNDEPLOYED",
            UNAVAILABLE = "UNAVAILABLE";
    private static final String SSH = "ssh",
            SEPARATOR = ":",
            REFS = "refs/",
            DASH = "-",
            DOT = ".",
            DOUBLE_DOT = "..",
            AT = "@",
            REFLOG = "@{",
            SLASH = "/",
            LOCK = ".lock";
    private static final Set<String> REPOSITORY_SCHEMES = Set.of("http", "https", SSH);
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}([0-9a-f]{24})?");

    private static final Pattern INVALID_REF_CHAR =
            Pattern.compile("[\\x00-\\x20\\x7f~^:?*\\[\\\\]");

    /** 当前登录账号可见的环境。 */
    private final EnvironmentService environments;

    /** 当前租户登记的候选部署目标。 */
    private final AssetGrantRepository assets;

    /** 校验上游目标及租户对构建的归属。 */
    private final DeployedAssets deployed;

    /** 固定构建的元数据。 */
    private final BuildGateway gateway;

    public record Item(
            /** 环境编号。 */
            UUID environmentId,
            /** 展示名称。 */
            String name,
            /** 部署可用状态。 */
            String state,
            /** 仅可用状态包含当前构建。 */
            UUID activeBuildId) {}

    public record Scope(
            /** 受理的环境。 */
            UUID environmentId,
            /** 环境展示名称。 */
            String environmentName,
            /** 当前生效构建。 */
            UUID buildId,
            /** 固定构建时区。 */
            String businessTimezone) {}

    public record Source(
            /** 查询环境编号。 */
            UUID environmentId,
            /** 环境展示名称。 */
            String environmentName,
            /** 无凭据的部署仓库地址。 */
            String repository,
            /** 生效目标的分支短名。 */
            String branchName,
            /** 实际生效构建编号。 */
            UUID activeBuildId,
            /** 部署指针与固定构建共同确认的完整提交。 */
            String activeCommitSha) {}

    private record Active(
            /** 租户登记且与上游吻合的目标。 */
            DeploymentKey key,
            /** 经过归属校验的活动指针。 */
            ActivePointer pointer) {}

    public List<Item> list() {
        var targets = assets.targets();
        return environments.list().items().stream()
                .map(
                        env -> {
                            try {
                                var scope = active(env, targets, null);
                                return new Item(
                                        env.environmentId(),
                                        env.name(),
                                        scope == null ? UNDEPLOYED : READY,
                                        scope == null ? null : scope.buildId());
                            } catch (RuntimeException failure) {
                                // 每个目标单独核实。一个上游故障不能清空其余环境。
                                return new Item(env.environmentId(), env.name(), UNAVAILABLE, null);
                            }
                        })
                .toList();
    }

    public Scope resolve(UUID environmentId, UUID expectedBuildId) {
        var env = environments.get(environmentId);
        var scope = active(env, assets.targets(), expectedBuildId);
        if (scope == null) {
            if (expectedBuildId != null) throw changed();
            throw new ResponseStatusException(HttpStatus.CONFLICT, "环境未部署");
        }
        return scope;
    }

    /** 只读核实来源；读取构建期间可能发生换版或另一个目标开始生效。 */
    public Source resolveSource(UUID environmentId, UUID expectedBuildId) {
        var env = environments.get(environmentId);
        try {
            var active = uniqueActive(environmentId, assets.targets());
            if (active == null) {
                if (expectedBuildId != null) throw changed();
                throw new ResponseStatusException(HttpStatus.CONFLICT, "环境未部署");
            }
            var key = active.key();
            var pointer = active.pointer();
            var view = fixedBuild(active);
            String sha = pointer.activeCommitSha();
            if (sha == null
                    || !COMMIT.matcher(sha).matches()
                    || !sha.equals(view.commitSha())
                    || env.name() == null
                    || env.name().isBlank()
                    || !publishableRepository(key.repository())
                    || !shortBranch(key.branchName())) throw unavailable();
            if (expectedBuildId != null && !expectedBuildId.equals(pointer.activeBuildId()))
                throw changed();

            // 再枚举所有候选，识别新目标、撤下以及 A→B→A 的指针版本变化。
            var confirmed = uniqueActive(environmentId, assets.targets());
            if (confirmed == null
                    || !key.equals(confirmed.key())
                    || !pointer.activeBuildId().equals(confirmed.pointer().activeBuildId())
                    || pointer.version() != confirmed.pointer().version()) throw changed();
            // 同一目标、构建和指针版本的两个提交互相矛盾，不能断言已经换版。
            if (!sha.equals(confirmed.pointer().activeCommitSha())) throw unavailable();
            return new Source(
                    environmentId,
                    env.name(),
                    key.repository(),
                    key.branchName(),
                    pointer.activeBuildId(),
                    sha);
        } catch (ResponseStatusException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            // 来源投影不转发上游消息，其中可能包含仓库地址和运维信息。
            throw unavailable();
        }
    }

    private static boolean shortBranch(String branch) {
        if (branch == null
                || branch.isEmpty()
                || branch.startsWith(REFS)
                || branch.startsWith(DASH)
                || branch.endsWith(DOT)
                || branch.equals(AT)
                || branch.contains(DOUBLE_DOT)
                || branch.contains(REFLOG)
                || INVALID_REF_CHAR.matcher(branch).find()) return false;
        for (var part : branch.split(SLASH, -1)) {
            if (part.isEmpty() || part.startsWith(DOT) || part.endsWith(LOCK)) return false;
        }
        return true;
    }

    private static boolean publishableRepository(String repository) {
        URI uri = URI.create(repository);
        return uri.getScheme() != null
                && REPOSITORY_SCHEMES.contains(uri.getScheme())
                && uri.getHost() != null
                && uri.getPath() != null
                && !uri.getPath().isBlank()
                && uri.getQuery() == null
                && uri.getFragment() == null
                && (uri.getUserInfo() == null
                        || SSH.equals(uri.getScheme()) && !uri.getUserInfo().contains(SEPARATOR));
    }

    private Scope active(EnvironmentView env, List<DeploymentKey> targets, UUID expected) {
        var active = uniqueActive(env.environmentId(), targets);
        if (active == null) return null;
        var build = active.pointer().activeBuildId();
        if (expected != null && !expected.equals(build)) throw changed();
        var view = fixedBuild(active);
        return new Scope(
                env.environmentId(), env.name(), build, view.execution().businessTimezone());
    }

    private Active uniqueActive(UUID environment, List<DeploymentKey> targets) {
        Active active = null;
        for (var target : targets) {
            if (!environment.equals(target.environmentId())) continue;
            var candidate = deployed.queryPointer(target);
            if (candidate == null) continue;
            if (active != null)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "环境存在多个生效目标");
            active = new Active(target, candidate);
        }
        return active;
    }

    private BuildView fixedBuild(Active active) {
        UUID build = active.pointer().activeBuildId();
        var key = active.key();
        var view = gateway.getBuild(build);
        if (view == null
                || !build.equals(view.buildId())
                || !key.repository().equals(view.repository())
                || !key.branchName().equals(view.branchName())
                || view.execution() == null
                || !key.environmentId().equals(view.execution().environmentId())
                || !view.catalogAvailable()
                || view.execution().businessTimezone() == null
                || view.execution().businessTimezone().isBlank()) throw unavailable();
        return view;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法核实生效构建快照");
    }

    public static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.GONE, "生效构建已切换，请重新解析指标");
    }
}
