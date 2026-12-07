package com.metricplatform.catalog;

import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.DatasetPolicyRepository.*;
import com.metricplatform.identity.TenantScope;
import com.metricplatform.security.PlatformPrincipal;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 将一个数据库快照中的当前账号属性、规则和固定构建成员解析为受信请求。 */
@Service
@RequiredArgsConstructor
public class DatasetPolicyResolver {
    private static final String IN = "IN",
            MODEL = "model",
            RESOURCE_TYPE = "resource_type",
            NAME = "name";

    /** 此租户的固定版本成员。 */
    private final AssetGrantRepository assets;

    /** 账号当前权限配置。 */
    private final DatasetPolicyRepository policies;

    /** 按固定版本核验物理字段。 */
    private final BuildGateway gateway;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DatasetPolicyContext resolve(UUID build, PlatformPrincipal actor) {
        return resolveAccess(build, actor).policy();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SqlQueryEnvelope resolveSql(
            UUID build, PlatformPrincipal actor, SqlQueryRequest request) {
        var access = resolveAccess(build, actor);
        if (access.readable().isEmpty()) throw new SecurityException("无权限查询数据集");
        return new SqlQueryEnvelope(
                request.sql(), request.limit(), access.readable(), access.policy());
    }

    private record DatasetAccess(List<String> readable, DatasetPolicyContext policy) {}

    private DatasetAccess resolveAccess(UUID build, PlatformPrincipal actor) {
        TenantScope.require(actor.tenantId());
        UUID user = actor.identityId();
        policies.requireAccount(user, false);
        if (!assets.ready(build)) throw DatasetPolicyFields.unresolved(build);
        var target = assets.target(build);
        checkUnmapped(build, target.environmentId(), user);

        // 无论底表是否单独授权，凡是固定构建的数据集成员都参与策略解析。
        var nodes = new HashMap<UUID, String>();
        var uniqueNodes = new HashSet<String>();
        var readable = new ArrayList<String>();
        for (var member : assets.members(build, user)) {
            if (!DeployedAssets.DATASET.equals(member.entry().kind())) continue;
            var node = member.entry().nodeId();
            if (!target.equals(member.target())
                    || node == null
                    || node.isBlank()
                    || !uniqueNodes.add(node)
                    || nodes.put(member.assetId(), node) != null)
                throw DatasetPolicyFields.unresolved(build);
            if (actor.manager() || member.granted()) readable.add(node);
        }
        var ids = List.copyOf(nodes.keySet());
        var attributes = new EnumMap<Attribute, List<String>>(Attribute.class);
        for (var value : policies.attributes(user))
            attributes
                    .computeIfAbsent(value.attribute(), key -> new ArrayList<>())
                    .add(value.value());

        // 只为含规则的成员读取封存证据，旧构建缺少字段清单时不能应用新规则。
        var fields = new HashMap<String, Map<String, String>>();
        var rows = new ArrayList<RowRule>();
        for (var rule : policies.rows(ids)) {
            String node = nodes.get(rule.assetId());
            verifyType(build, node, rule.columnName(), rule.columnType(), fields);
            var values = attributes.getOrDefault(rule.attribute(), List.of());
            rows.add(
                    new RowRule(
                            node,
                            rule.columnName(),
                            rule.columnType(),
                            IN,
                            DatasetPolicyFields.convert(rule.columnType(), values, build)));
        }
        var columns = new LinkedHashMap<String, List<String>>();
        for (var rule : policies.denials(ids, user)) {
            String node = nodes.get(rule.assetId());
            verifyType(build, node, rule.columnName(), rule.columnType(), fields);
            columns.computeIfAbsent(node, key -> new ArrayList<>()).add(rule.columnName());
        }
        var policy =
                new DatasetPolicyContext(
                        build,
                        List.copyOf(rows),
                        columns.entrySet().stream()
                                .map(e -> new ColumnRule(e.getKey(), List.copyOf(e.getValue())))
                                .toList());
        return new DatasetAccess(List.copyOf(readable), policy);
    }

    private void checkUnmapped(UUID build, UUID environment, UUID user) {
        var omitted = new HashSet<>(policies.unmappedPolicyNames(build, environment, user));
        if (omitted.isEmpty()) return;
        var catalog = gateway.catalog(build);
        if (catalog == null || !catalog.isArray()) throw DatasetPolicyFields.unresolved(build);
        for (var node : catalog) {
            if (!node.path(RESOURCE_TYPE).isTextual()) throw DatasetPolicyFields.unresolved(build);
            if (MODEL.equals(node.path(RESOURCE_TYPE).textValue())
                    && (!node.path(NAME).isTextual()
                            || omitted.contains(node.path(NAME).textValue())))
                throw DatasetPolicyFields.unresolved(build);
        }
    }

    private void verifyType(
            UUID build,
            String node,
            String column,
            String type,
            Map<String, Map<String, String>> evidence) {
        if (node == null) throw DatasetPolicyFields.unresolved(build);
        var fields =
                evidence.computeIfAbsent(
                        node, key -> DatasetPolicyFields.read(gateway, build, key));
        if (!DatasetPolicyFields.type(fields, column, build).equals(type))
            throw DatasetPolicyFields.unresolved(build);
    }
}
