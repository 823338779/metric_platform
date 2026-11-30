package com.metricplatform.catalog;

import com.metricplatform.catalog.DatasetPolicyRepository.*;
import com.metricplatform.identity.TenantScope;
import com.metricplatform.identity.audit.PlatformIdentityAuditWriter;
import com.metricplatform.security.PlatformPrincipal;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 管理者按租户、稳定数据集和具体账号配置当前策略。 */
@Service
@RequiredArgsConstructor
public class DatasetPolicyService {
    private static final String REPLACED = "DATASET_POLICY_REPLACED",
            DELETED = "DATASET_POLICY_DELETED",
            ASSET = "deployed_asset",
            SUCCESS = "SUCCEEDED";

    /** 稳定资产和固定构建成员。 */
    private final AssetGrantRepository assets;

    /** 包含账号和字段类型的当前策略。 */
    private final DatasetPolicyRepository store;

    /** 生效部署和指针版本。 */
    private final DeployedAssets deployed;

    /** 固定版本的物理字段证据。 */
    private final BuildGateway gateway;

    /** 只记录变更主体和目标。 */
    private final PlatformIdentityAuditWriter audit;

    public record RowCondition(
            /** 精确列名。 */
            String columnName,
            /** 属性来源。 */
            Attribute attribute) {}

    public record ColumnDenial(
            /** 被限制账号。 */
            UUID accountId,
            /** 禁止列名。 */
            String columnName) {}

    public record Policy(
            /** 数据集行条件。 */
            List<RowCondition> rowConditions,
            /** 各账号的字段拒绝项。 */
            List<ColumnDenial> columnDenials) {}

    public record Replacement(
            /** 打开表单时的生效构建。 */
            UUID buildId,
            /** 全量行规则。 */
            List<RowCondition> rowConditions,
            /** 全量列规则。 */
            List<ColumnDenial> columnDenials) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Policy get(PlatformPrincipal actor, UUID asset) {
        actor.requireManager();
        TenantScope.require(actor.tenantId());
        store.requireDataset(asset, false);
        return read(asset);
    }

    private Policy read(UUID asset) {
        return new Policy(
                store.rows(List.of(asset)).stream()
                        .map(r -> new RowCondition(r.columnName(), r.attribute()))
                        .toList(),
                store.denials(List.of(asset), null).stream()
                        .map(d -> new ColumnDenial(d.accountId(), d.columnName()))
                        .toList());
    }

    /** 在数据集行锁内验证全表单，提交前再次检查部署指针。 */
    @Transactional
    public Policy replace(PlatformPrincipal actor, UUID asset, Replacement input) {
        actor.requireManager();
        TenantScope.require(actor.tenantId());
        store.requireDataset(asset, true);
        if (input.buildId() == null
                || input.rowConditions() == null
                || input.columnDenials() == null) throw new IllegalArgumentException("缺少构建或完整规则集合");
        UUID build = input.buildId();
        // 目标由表单构建对应的真实成员确定，不能以历史构建混入同名资产。
        var target = assets.target(build);
        var pointer = deployed.currentPointer(target);
        if (pointer == null || !build.equals(pointer.activeBuildId())) throw changed();
        var matches =
                assets.members(build, actor.identityId()).stream()
                        .filter(
                                a ->
                                        asset.equals(a.assetId())
                                                && target.equals(a.target())
                                                && DeployedAssets.DATASET.equals(a.entry().kind()))
                        .toList();
        if (matches.size() != 1) throw changed();
        var fields = DatasetPolicyFields.read(gateway, build, matches.getFirst().entry().nodeId());

        // 行条件的固定 IN 操作只接受支持精确转换的字段，列拒绝可应用于任意已知类型。
        var rows = new ArrayList<StoredRow>();
        var seen = new HashSet<String>();
        for (var r : input.rowConditions()) {
            if (r == null
                    || r.columnName() == null
                    || r.attribute() == null
                    || !seen.add(r.columnName())) throw new IllegalArgumentException("行条件无效或目标重复");
            String type = DatasetPolicyFields.type(fields, r.columnName(), build);
            if (!DatasetPolicyFields.rowType(type)) throw DatasetPolicyFields.unresolved(build);
            rows.add(new StoredRow(asset, r.columnName(), type, r.attribute()));
        }
        var denials = new ArrayList<StoredDenial>();
        var accounts = new HashSet<UUID>();
        var denied = new HashSet<ColumnDenial>();
        for (var d : input.columnDenials()) {
            if (d == null || d.accountId() == null || d.columnName() == null || !denied.add(d))
                throw new IllegalArgumentException("列拒绝条目无效或重复");
            if (accounts.add(d.accountId())) store.requireAccount(d.accountId(), false);
            denials.add(
                    new StoredDenial(
                            asset,
                            d.accountId(),
                            d.columnName(),
                            DatasetPolicyFields.type(fields, d.columnName(), build)));
        }
        store.replaceRules(asset, rows, denials);
        if (!pointer.equals(deployed.livePointer(target))) throw changed();
        audit.write(actor, REPLACED, ASSET, asset, SUCCESS, Map.of());
        return read(asset);
    }

    @Transactional
    public void delete(PlatformPrincipal actor, UUID asset) {
        actor.requireManager();
        TenantScope.require(actor.tenantId());
        // 已经失效的列或已下线的数据集仍可清理原规则。
        store.requireDataset(asset, true);
        store.replaceRules(asset, List.of(), List.of());
        audit.write(actor, DELETED, ASSET, asset, SUCCESS, Map.of());
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "部署或构建成员已变化，请刷新数据集");
    }
}
