package com.metricplatform.catalog;

import static com.metricplatform.catalog.DeployedAssets.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.catalog.AssetGrantRepository.Asset;
import com.metricplatform.catalog.BuildContracts.CatalogSearch;
import com.metricplatform.catalog.BuildContracts.ResourceSummary;
import com.metricplatform.catalog.QueryEnvironmentResolver.Scope;
import com.metricplatform.security.PlatformPrincipal;
import com.metricplatform.security.TenantAssets;
import java.util.*;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 固定构建的原生目录和本次请求的成员授权分别读取，重名检查覆盖整份目录。 */
@Service
@RequiredArgsConstructor
public class AssetDiscoveryService {
    public static final String TOOL = "search_assets";
    private static final String KIND = "assetType",
            ASSET = "assetId",
            LABEL = "label",
            DESCRIPTION = "description",
            GRANTED = "granted",
            RESOURCE = "resourceId",
            QUERY_NAME = "queryName",
            UNIQUE = "queryNameUnique",
            SEMANTIC_ID = "semanticModelId",
            DIM_NAME = "dimensionName",
            DATASET_ID = "datasetAssetId",
            ID = "unique_id",
            NATIVE_TYPE = "resource_type",
            NATIVE_METRIC = "metric",
            MODEL = "model",
            SEMANTIC = "semantic_model",
            DIMS = "dimensions",
            DEPS = "depends_on",
            NODES = "nodes",
            ALL = "ALL",
            QUERYABLE = "QUERYABLE",
            SEP = "\u0000";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 固定构建的账号授权成员。 */
    private final AssetGrantRepository grants;

    /** 固定构建的 dbt 资源和摘要读取端口。 */
    private final BuildGateway gateway;

    /** 账号及筛选条件绑定的分页游标。 */
    private final TenantAssets pages;

    public TenantAssets.Page<Map<String, Object>> search(
            Scope scope,
            List<String> assetTypes,
            String keyword,
            String access,
            int limit,
            String cursor) {
        var types =
                new TreeSet<>(
                        assetTypes == null ? List.of(DATASET, DIMENSION, METRIC) : assetTypes);
        String term = normalize(keyword), mode = access == null ? ALL : access;
        var actor = PlatformPrincipal.current();
        if (!grants.ready(scope.buildId())) throw new IllegalStateException("授权目录尚未就绪");
        var members = grants.members(scope.buildId(), actor.identityId());
        if (members.stream()
                .anyMatch(a -> !scope.environmentId().equals(a.target().environmentId())))
            throw new IllegalStateException("授权成员环境不匹配");
        var byNode = new HashMap<String, Asset>();
        for (var a : members)
            if (!DIMENSION.equals(a.entry().kind())) byNode.put(a.entry().nodeId(), a);
        var catalog = gateway.catalog(scope.buildId());
        if (catalog == null || !catalog.isArray()) throw new IllegalStateException("缺少构建目录");
        var nodes = new HashMap<String, JsonNode>();
        var counts = new HashMap<String, Integer>();
        for (var node : catalog) {
            var id = required(node, ID);
            if (nodes.put(id, node) != null) throw new IllegalStateException("原生资源标识重复");
            if (NATIVE_METRIC.equals(required(node, NATIVE_TYPE)))
                counts.merge(required(node, NAME), 1, Integer::sum);
        }
        // dbt ls 默认省略标签与说明，按原生类型批量补齐，不按指标或数据集逐个读取。
        var summaries = new HashMap<String, ResourceSummary>();
        for (var nativeType : List.of(MODEL, NATIVE_METRIC)) {
            if (!types.contains(MODEL.equals(nativeType) ? DATASET : METRIC)) continue;
            if (nodes.values().stream()
                    .anyMatch(
                            n ->
                                    nativeType.equals(n.path(NATIVE_TYPE).asText())
                                            && (!n.has(LABEL) || !n.has(DESCRIPTION))))
                loadSummaries(scope.buildId(), nativeType, summaries);
        }
        var rows = new TreeMap<String, Map<String, Object>>();
        for (var node : nodes.values()) {
            var nativeType = node.path(NATIVE_TYPE).asText();
            boolean metric = NATIVE_METRIC.equals(nativeType);
            String type = metric ? METRIC : DATASET;
            if ((!metric && !MODEL.equals(nativeType)) || !types.contains(type)) continue;
            String id = required(node, ID), name = required(node, NAME);
            var row = base(type, byNode.get(id), name, node);
            var summary = summaries.get(id);
            if (summary != null) {
                if (!name.equals(summary.name())) throw new IllegalStateException("目录名称不一致");
                row.put(LABEL, summary.label());
                row.put(DESCRIPTION, optional(summary.description()));
            }
            row.put(RESOURCE, id);
            boolean unique = !metric || counts.get(name) == 1;
            if (metric) {
                row.put(QUERY_NAME, name);
                row.put(UNIQUE, unique);
            }
            if (QUERYABLE.equals(mode) && (!Boolean.TRUE.equals(row.get(GRANTED)) || !unique))
                continue;
            if (matches(row, term)
                    || dependencies(node).stream().anyMatch(d -> normalize(d).contains(term)))
                rows.put(type + SEP + id, row);
        }
        if (types.contains(DIMENSION)) {
            var models = new HashMap<String, JsonNode>();
            for (var a : members) {
                var e = a.entry();
                if (!DIMENSION.equals(e.kind())
                        || QUERYABLE.equals(mode) && !(actor.manager() || a.granted())) continue;
                var model =
                        models.computeIfAbsent(
                                e.nodeId(),
                                id -> semanticModel(scope.buildId(), id, nodes.get(id)));
                JsonNode detail = null;
                for (var dim : model.path(DIMS))
                    if (e.dimensionName().equals(dim.path(NAME).asText())) {
                        detail = dim;
                        break;
                    }
                var row = base(DIMENSION, a, e.dimensionName(), detail);
                row.put(SEMANTIC_ID, e.nodeId());
                row.put(MODEL_NAME, e.queryName());
                row.put(DIM_NAME, e.dimensionName());
                var datasets =
                        dependencies(model).stream()
                                .filter(id -> id.startsWith(MODEL + DOT))
                                .distinct()
                                .toList();
                if (datasets.size() == 1 && byNode.containsKey(datasets.getFirst()))
                    row.put(DATASET_ID, byNode.get(datasets.getFirst()).assetId());
                if (matches(row, term))
                    rows.put(DIMENSION + SEP + e.nodeId() + SEP + e.dimensionName(), row);
            }
        }
        return pages.page(
                scope.environmentId(),
                cursor,
                limit,
                rows,
                TOOL,
                scope.buildId().toString(),
                String.join(SEP, types),
                term,
                mode);
    }

    private JsonNode semanticModel(UUID build, String id, JsonNode node) {
        if (node == null || !SEMANTIC.equals(node.path(NATIVE_TYPE).textValue()))
            throw new IllegalStateException("登记维度缺少所属语义模型");
        if (node.path(DIMS).isArray()) return node;
        var detail = gateway.resource(build, id);
        if (!build.equals(detail.buildId()) || !id.equals(detail.resourceId()))
            throw new IllegalStateException("语义模型身份不一致");
        var model = JSON.<JsonNode>valueToTree(detail.resource());
        if (!id.equals(model.path(ID).textValue()) || !model.path(DIMS).isArray())
            throw new IllegalStateException("语义模型缺少维度定义");
        return model;
    }

    private void loadSummaries(UUID build, String kind, Map<String, ResourceSummary> summaries) {
        String cursor = null;
        var seen = new HashSet<String>();
        do {
            if (!seen.add(cursor)) throw new IllegalStateException("上游目录分页游标重复");
            var page =
                    gateway.searchCatalog(
                            build, new CatalogSearch(kind + DOT, null, kind, cursor, 200));
            for (var row : page.items()) summaries.put(row.resourceId(), row);
            cursor = page.nextCursor();
        } while (cursor != null);
    }

    private static List<String> dependencies(JsonNode node) {
        var ids = new ArrayList<String>();
        for (var dep : node.path(DEPS).path(NODES)) if (dep.isTextual()) ids.add(dep.textValue());
        return ids;
    }

    private static Map<String, Object> base(String kind, Asset asset, String name, JsonNode node) {
        var row = new LinkedHashMap<String, Object>();
        row.put(KIND, kind);
        row.put(ASSET, asset == null ? null : asset.assetId());
        row.put(NAME, name);
        row.put(LABEL, node == null ? null : optional(node.path(LABEL).textValue()));
        row.put(DESCRIPTION, node == null ? null : optional(node.path(DESCRIPTION).textValue()));
        row.put(
                GRANTED,
                asset != null && (asset.granted() || PlatformPrincipal.current().manager()));
        return row;
    }

    private static String required(JsonNode node, String key) {
        var value = node.path(key).textValue();
        if (value == null || value.isBlank()) throw new IllegalStateException("目录缺少资源身份");
        return value;
    }

    private static String optional(String text) {
        return text == null || text.isBlank() ? null : text;
    }

    public static String normalize(String text) {
        return text == null ? EMPTY : text.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean matches(Map<String, Object> row, String term) {
        return Stream.of(NAME, LABEL, DESCRIPTION, RESOURCE, SEMANTIC_ID, MODEL_NAME, DIM_NAME)
                .map(row::get)
                .filter(String.class::isInstance)
                .map(v -> normalize((String) v))
                .anyMatch(value -> value.contains(term));
    }
}
