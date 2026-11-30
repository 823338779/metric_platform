package com.metricplatform.query;

import com.metricplatform.catalog.AssetAccessService;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.BuildGateway;
import com.metricplatform.catalog.api.BuildRequestParser;
import com.metricplatform.environment.EnvironmentBuildGateway;
import com.metricplatform.security.PlatformPrincipal;
import com.metricplatform.security.TenantAssets;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 查询绑定指定构建并保留登录身份；平台不重新解释引擎选择。 */
@Service
@RequiredArgsConstructor
public class QueryService {
    /** 服务权威读取与查询端口。 */
    private final BuildGateway gateway;

    /** 完整执行快照元信息门面，资源查询使用固定 buildId。 */
    private final EnvironmentBuildGateway builds;

    /** 受理查询的用户归因存储。 */
    private final QueryAuditRepository audit;

    /** 业务请求需要确认构建属于当前登录租户。 */
    private final TenantAssets ownership;

    /** 执行前重新检查账号当前的资产授权。 */
    private final AssetAccessService access;

    public record Execution(
            /** 实际提交的请求。 */
            QueryRequest appliedQuery,
            /** 固定构建的执行回执。 */
            ResultPage result) {}

    /** 上游响应与请求的固定构建不一致。 */
    public static final class MismatchedBuild extends IllegalStateException {
        MismatchedBuild() {
            super("服务返回了不同构建的查询");
        }
    }

    public Execution submit(UUID buildId, String body) {
        var principal = PlatformPrincipal.current();
        ownership.requireTenantBuild(buildId);
        var request = BuildRequestParser.parse(body, QueryRequest.class);
        // EXPLAIN 只编译 SQL，沿用平台的租户内口径可见性。
        if (!principal.manager() && request.mode() != QueryMode.EXPLAIN)
            request = access.check(buildId, request);
        // 新请求确认服务的实时能力，历史投影不能作为执行许可。
        builds.getBuild(buildId);
        var query = gateway.query(buildId, request);
        if (!buildId.equals(query.buildId())) throw new MismatchedBuild();
        // 本地审计身份仅供归因，不作为服务查询身份返回或用于结果读取。
        audit.record(UUID.randomUUID(), buildId, principal.identityId());
        return new Execution(request, query);
    }
}
