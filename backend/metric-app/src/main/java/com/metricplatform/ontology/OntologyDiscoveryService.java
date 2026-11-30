package com.metricplatform.ontology;

import com.metricplatform.catalog.AssetDiscoveryService;
import com.metricplatform.catalog.AssetGrantRepository;
import com.metricplatform.catalog.OntologyBindingService;
import com.metricplatform.catalog.QueryEnvironmentResolver.Scope;
import com.metricplatform.ontology.OntologyContracts.*;
import com.metricplatform.security.PlatformPrincipal;
import com.metricplatform.security.TenantAssets;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 普通账号的直接关系投影，只允许已获当前构建数据集权限的端点参与查找。 */
@Service
@RequiredArgsConstructor
public class OntologyDiscoveryService {
    public static final String LIST = "list_ontology_objects", TOPOLOGY = "get_ontology_topology";
    private static final String DATASET = "DATASET",
            RELATION = "RELATION",
            REVISION = "revision",
            ITEMS = "items",
            NEXT = "nextCursor",
            BINDING_BUILD = "bindingBuildId",
            EMPTY = "";

    /** 租户环境内的图快照。 */
    private final OntologyStore store;

    /** 当前构建和图版本的既有绑定报告。 */
    private final OntologyBindingService bindings;

    /** 当前账号的数据集使用权。 */
    private final AssetGrantRepository grants;

    /** 账号及筛选条件绑定的游标。 */
    private final TenantAssets pages;

    public static final class RevisionChanged extends RuntimeException {}

    private record Visible(
            OntologyContracts.Scope scope, Topology graph, Map<UUID, ObjectType> objects) {}

    private record ObjectRow(UUID objectId, String name, String description, UUID datasetAssetId) {}

    private record Endpoint(
            UUID objectId, String objectName, UUID propertyId, String propertyName) {}

    private record Edge(
            UUID relationId,
            String name,
            String description,
            Endpoint source,
            Endpoint target,
            Cardinality cardinality,
            BindingStatus bindingStatus) {}

    private Visible visible(Scope scope, Long expected) {
        var actor = PlatformPrincipal.current();
        if (!grants.ready(scope.buildId())) throw new IllegalStateException("授权目录尚未就绪");
        var allowed =
                grants.members(scope.buildId(), actor.identityId()).stream()
                        .filter(
                                a ->
                                        DATASET.equals(a.entry().kind())
                                                && (actor.manager() || a.granted())
                                                && scope.environmentId()
                                                        .equals(a.target().environmentId()))
                        .map(AssetGrantRepository.Asset::assetId)
                        .collect(Collectors.toSet());
        var graphScope = new OntologyContracts.Scope(actor.tenantId(), scope.environmentId());
        var graph = store.read(graphScope);
        if (expected != null && graph.revision() != expected) throw new RevisionChanged();
        var objects =
                graph.objects().stream()
                        .filter(o -> allowed.contains(o.datasetAssetId()))
                        .collect(Collectors.toMap(ObjectType::id, o -> o));
        return new Visible(graphScope, graph, objects);
    }

    public Map<String, Object> listObjects(
            Scope scope, Long expected, String keyword, int limit, String cursor) {
        var view = visible(scope, expected);
        var term = AssetDiscoveryService.normalize(keyword);
        var rows = new TreeMap<String, ObjectRow>();
        for (var obj : view.objects().values()) {
            if (!AssetDiscoveryService.normalize(obj.name()).contains(term)
                    && !AssetDiscoveryService.normalize(obj.description()).contains(term)) continue;
            rows.put(
                    obj.id().toString(),
                    new ObjectRow(obj.id(), obj.name(), obj.description(), obj.datasetAssetId()));
        }
        var page =
                pages.page(
                        scope.environmentId(),
                        cursor,
                        limit,
                        rows,
                        LIST,
                        scope.buildId().toString(),
                        Long.toString(view.graph().revision()),
                        term);
        return result(view, page);
    }

    public Map<String, Object> topology(
            Scope scope, long expected, UUID object, UUID target, int limit, String cursor) {
        var view = visible(scope, expected);
        if (!view.objects().containsKey(object)
                || target != null && !view.objects().containsKey(target))
            throw TenantAssets.missing();
        var report = bindings.savedReport(view.scope(), scope.buildId(), expected);
        var statuses = new HashMap<UUID, BindingStatus>();
        report.ifPresent(
                r ->
                        r.findings().stream()
                                .filter(f -> RELATION.equals(f.kind()))
                                .forEach(f -> statuses.put(f.id(), f.status())));
        var rows = new TreeMap<String, Edge>();
        for (var r : view.graph().relations()) {
            var from = view.objects().get(r.sourceObjectId());
            var to = view.objects().get(r.targetObjectId());
            if (from == null || to == null) continue;
            boolean outgoing =
                    from.id().equals(object) && (target == null || target.equals(to.id()));
            boolean incoming =
                    to.id().equals(object) && (target == null || target.equals(from.id()));
            if (!outgoing && !incoming) continue;
            rows.put(
                    r.id().toString(),
                    new Edge(
                            r.id(),
                            r.name(),
                            r.description(),
                            endpoint(from, r.sourcePropertyId()),
                            endpoint(to, r.targetPropertyId()),
                            r.cardinality(),
                            statuses.getOrDefault(r.id(), BindingStatus.UNVERIFIED)));
        }
        var page =
                pages.page(
                        scope.environmentId(),
                        cursor,
                        limit,
                        rows,
                        TOPOLOGY,
                        scope.buildId().toString(),
                        Long.toString(expected),
                        object.toString(),
                        Objects.toString(target, EMPTY));
        var result = result(view, page);
        // 仅当本页可见关系确有证据时公开其构建，隐藏端点的检查不影响回执。
        boolean hasEvidence =
                page.items().stream().anyMatch(edge -> statuses.containsKey(edge.relationId()));
        result.put(BINDING_BUILD, hasEvidence ? scope.buildId() : null);
        return result;
    }

    private static Endpoint endpoint(ObjectType object, UUID propertyId) {
        var prop =
                object.properties().stream()
                        .filter(p -> propertyId.equals(p.id()))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("关联属性不存在"));
        return new Endpoint(object.id(), object.name(), prop.id(), prop.name());
    }

    private Map<String, Object> result(Visible view, TenantAssets.Page<?> page) {
        // 授权及报告读取期间可能已发生编辑；发布前丢弃跨版本的投影。
        if (store.read(view.scope()).revision() != view.graph().revision())
            throw new RevisionChanged();
        var result = new LinkedHashMap<String, Object>();
        result.put(REVISION, view.graph().revision());
        result.put(ITEMS, page.items());
        result.put(NEXT, page.nextCursor());
        return result;
    }
}
