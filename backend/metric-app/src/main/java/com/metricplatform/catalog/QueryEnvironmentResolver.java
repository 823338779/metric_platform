package com.metricplatform.catalog;

import com.metricplatform.catalog.BuildContracts.BuildView;
import com.metricplatform.catalog.BuildContracts.DeploymentKey;
import com.metricplatform.catalog.DeployedAssets.ActivePointer;
import com.metricplatform.environment.EnvironmentService;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 从租户登记的目标和上游部署指针解析环境，时区固定到构建快照。 */
@Service
@RequiredArgsConstructor
public class QueryEnvironmentResolver {
    /** 当前登录账号可见的环境。 */
    private final EnvironmentService environments;

    /** 当前租户登记的候选部署目标。 */
    private final AssetGrantRepository assets;

    /** 校验上游目标及租户对构建的归属。 */
    private final DeployedAssets deployed;

    /** 固定构建的元数据。 */
    private final BuildGateway gateway;

    public record Scope(
            /** 受理的环境。 */
            UUID environmentId,
            /** 环境展示名称。 */
            String environmentName,
            /** 当前生效构建。 */
            UUID buildId,
            /** 固定构建时区。 */
            String businessTimezone) {}

    private record Active(
            /** 租户登记且与上游吻合的目标。 */
            DeploymentKey key,
            /** 经过归属校验的活动指针。 */
            ActivePointer pointer) {}

    public Scope resolve(UUID environmentId, UUID expectedBuildId) {
        var env = environments.get(environmentId);
        var active = uniqueActive(environmentId, assets.targets());
        if (active == null) {
            if (expectedBuildId != null) throw changed();
            throw new ResponseStatusException(HttpStatus.CONFLICT, "环境没有生效构建");
        }
        UUID buildId = active.pointer().activeBuildId();
        if (expectedBuildId != null && !expectedBuildId.equals(buildId)) throw changed();
        var view = fixedBuild(active);
        return new Scope(environmentId, env.name(), buildId, view.execution().businessTimezone());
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
