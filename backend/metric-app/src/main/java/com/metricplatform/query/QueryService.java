package com.metricplatform.query;

import com.metricplatform.catalog.AssetAccessService;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.BuildGateway;
import com.metricplatform.catalog.DatasetPolicyResolver;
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

    /** 取数使用当前账号及固定构建的行列规则。 */
    private final DatasetPolicyResolver policies;

    private static final String SUCCESS = "SUCCEEDED", DENIED = "DENIED", FAILED = "FAILED";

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
        String outcome = FAILED;
        try {
            // EXPLAIN 只编译 SQL，沿用平台的租户内口径可见性。
            if (!principal.manager() && request.mode() != QueryMode.EXPLAIN)
                request = access.check(buildId, request);
            builds.getBuild(buildId);
            ResultPage query;
            if (request.mode() == QueryMode.QUERY) {
                var policy = policies.resolve(buildId, principal);
                // 策略解析可能等待固定构建的字段证据，读者执行前必须再次核对生效部署。
                if (!principal.manager()) access.requireLive(buildId);
                query = gateway.queryMetrics(buildId, request, policy);
            } else {
                query = gateway.query(buildId, request);
            }
            if (!buildId.equals(query.buildId()) || request.mode() != query.mode())
                throw new MismatchedBuild();
            outcome = SUCCESS;
            return new Execution(request, query);
        } catch (BuildGateway.Failure failure) {
            outcome = failure.error().code();
            throw failure;
        } catch (SecurityException
                | org.springframework.security.access.AccessDeniedException failure) {
            outcome = DENIED;
            throw failure;
        } finally {
            // 拒绝和执行成功都可归因。保存错误码，避免引入底层异常文本和权限值。
            audit.record(
                    UUID.randomUUID(),
                    buildId,
                    principal.identityId(),
                    request.mode().name(),
                    outcome);
        }
    }

    public SqlQueryResult submitSql(UUID buildId, String body) {
        var actor = PlatformPrincipal.current();
        ownership.requireTenantBuild(buildId);
        String outcome = FAILED;
        try {
            var request = BuildRequestParser.parseSql(body);
            builds.getBuild(buildId);
            access.requireCurrent(buildId);
            var envelope = policies.resolveSql(buildId, actor, request);
            access.requireLive(buildId);
            var result = gateway.querySql(buildId, envelope);
            if (!buildId.equals(result.buildId())) throw new MismatchedBuild();
            outcome = SUCCESS;
            return result;
        } catch (BuildGateway.Failure failure) {
            outcome = failure.error().code();
            throw failure;
        } catch (SecurityException
                | org.springframework.security.access.AccessDeniedException failure) {
            outcome = DENIED;
            throw failure;
        } finally {
            audit.record(UUID.randomUUID(), buildId, actor.identityId(), "SQL", outcome);
        }
    }
}
