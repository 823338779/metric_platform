package com.metricplatform.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.QueryEnvironmentResolver.Scope;
import com.metricplatform.ontology.OntologyDiscoveryService;
import com.metricplatform.query.QueryService;
import com.metricplatform.security.TenantAssets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 将公开工具投影到平台原有的环境、目录、授权和审计入口。 */
@Service
@RequiredArgsConstructor
public class MetricMcpTools {
    private static final String SOURCE_VIEW = "source", PATH = "path", CONTENT = "content";
    private static final String OFFSET = "offset", NEXT_OFFSET = "nextOffset";
    private static final int SOURCE_PAGE_SIZE = 3200;
    private static final String ENVIRONMENTS = "list_query_environments",
            SOURCE = "get_query_environment_source",
            READ_SOURCE = "read_resource_source",
            SEARCH = "search_metrics",
            DEFINITION = "get_metric_definition",
            DIMENSIONS = "list_metric_dimensions",
            VALUES = "list_dimension_values",
            QUERY = "query_metrics";
    private static final String ENV = "environmentId",
            EXPECTED = "expectedBuildId",
            SCOPE = "scope",
            ITEMS = "items",
            CURSOR = "cursor",
            KEYWORD = "keyword",
            METRIC = "metric",
            LIMIT = "limit",
            NEXT = "nextCursor",
            ID = "resourceId",
            RESOURCE_TYPE = "resource_type",
            NATIVE_ID = "unique_id",
            QUERY_NAME = "queryName",
            UNIQUE = "queryNameUnique",
            LABEL = "label",
            DESCRIPTION = "description",
            NAME = "name",
            METRIC_TYPE = "metricType",
            TYPE = "type",
            PARAMS = "type_params",
            FILTER = "filter",
            UNIT = "unit",
            META = "meta",
            CONFIG = "config",
            BODY = "definition",
            METRICS = "metrics",
            OPTIONS = "dimensions",
            OPTION = "dimensionOptionId",
            MODE = "mode",
            RANGE = "normalizedTimeRange",
            APPLIED = "appliedQuery",
            SHA = "commitSha",
            SQL = "sql",
            ROWS = "rows",
            COLUMNS = "columns",
            TRUNCATED = "resultTruncated",
            START = "startTime",
            END = "endTime",
            ASSET_TYPES = "assetTypes",
            ACCESS = "access",
            EXPECTED_REVISION = "expectedRevision",
            OBJECT_ID = "objectId",
            TARGET_OBJECT_ID = "targetObjectId",
            INVALID_SERVICE_RESPONSE = "INVALID_SERVICE_RESPONSE";
    private static final Set<String> DIMENSION_FIELDS =
            Set.of(
                    "optionId",
                    NAME,
                    "displayName",
                    "semanticModelName",
                    "dimensionType",
                    "granularities",
                    "operators",
                    "granted");

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private interface OptionalGrain {}

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .addMixIn(SelectedDimension.class, OptionalGrain.class)
                    .build();

    /** 按环境检验生效构建与业务时区。 */
    private final QueryEnvironmentResolver environments;

    /** 既有租户范围及绑定筛选条件的分页游标。 */
    private final TenantAssets ownership;

    /** 固定构建的目录及原生资源读取。 */
    private final BuildGateway gateway;

    /** 带当前账号授权的维度选项。 */
    private final AssetAccessService access;

    /** REST 和 MCP 共用的受权查询用例。 */
    private final QueryService queries;

    /** 当前账号在固定构建中的资产目录。 */
    private final AssetDiscoveryService assets;

    /** 按可见数据集裁剪的本体目录和拓扑。 */
    private final OntologyDiscoveryService ontology;

    Object call(String tool, Map<String, Object> args) {
        if (ENVIRONMENTS.equals(tool)) return Map.of(ITEMS, environments.list());
        UUID environment = UUID.fromString((String) args.get(ENV));
        UUID expected =
                args.containsKey(EXPECTED) ? UUID.fromString((String) args.get(EXPECTED)) : null;
        if (SOURCE.equals(tool)) {
            // UUID.fromString 会接受缩短的分组；来源请求必须提供契约声明的完整 UUID。
            if (!environment.toString().equalsIgnoreCase((String) args.get(ENV))
                    || expected != null
                            && !expected.toString().equalsIgnoreCase((String) args.get(EXPECTED)))
                throw new IllegalArgumentException("环境或构建 UUID 无效");
            return environments.resolveSource(environment, expected);
        }
        if (expected == null
                && (!Set.of(SEARCH, AssetDiscoveryService.TOOL, OntologyDiscoveryService.LIST)
                                .contains(tool)
                        || args.containsKey(CURSOR))) throw new IllegalArgumentException("需要固定构建");
        if (OntologyDiscoveryService.LIST.equals(tool)
                && args.containsKey(CURSOR)
                && !args.containsKey(EXPECTED_REVISION))
            throw new IllegalArgumentException("本体续页需要固定图版本");
        var scope = environments.resolve(environment, expected);
        Map<String, Object> result;
        try {
            result =
                    switch (tool) {
                        case AssetDiscoveryService.TOOL -> discover(scope, args);
                        case OntologyDiscoveryService.LIST ->
                                ontology.listObjects(
                                        scope,
                                        revision(args),
                                        (String) args.get(KEYWORD),
                                        limit(args),
                                        (String) args.get(CURSOR));
                        case OntologyDiscoveryService.TOPOLOGY ->
                                ontology.topology(
                                        scope,
                                        revision(args),
                                        uuid(args, OBJECT_ID),
                                        uuid(args, TARGET_OBJECT_ID),
                                        limit(args),
                                        (String) args.get(CURSOR));
                        case SEARCH -> search(scope, args);
                        case DEFINITION -> definition(scope, (String) args.get(ID));
                        case READ_SOURCE ->
                                readResourceSource(
                                        scope,
                                        (String) args.get(ID),
                                        ((Number) args.getOrDefault(OFFSET, 0)).intValue());
                        case DIMENSIONS -> dimensions(scope, args);
                        case VALUES, QUERY -> query(scope, args, VALUES.equals(tool));
                        default -> throw new IllegalArgumentException("未知工具");
                    };
        } catch (BuildGateway.Failure failure) {
            // 上游读旧构建时可能先返回产物已清理。先判断是否已换版，再保留原生诊断。
            if (failure.status() == 404
                    || failure.status() == 410
                    || INVALID_SERVICE_RESPONSE.equals(failure.error().code()))
                environments.resolve(environment, scope.buildId());
            throw failure;
        }
        environments.resolve(environment, scope.buildId());
        result.put(SCOPE, scope);
        return result;
    }

    private static UUID uuid(Map<String, Object> args, String key) {
        return args.containsKey(key) ? UUID.fromString((String) args.get(key)) : null;
    }

    private static Long revision(Map<String, Object> args) {
        if (!args.containsKey(EXPECTED_REVISION)) return null;
        try {
            return new java.math.BigDecimal(args.get(EXPECTED_REVISION).toString())
                    .longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("图版本无效", invalid);
        }
    }

    private static int limit(Map<String, Object> args) {
        return ((Number) args.getOrDefault(LIMIT, 20)).intValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> discover(Scope scope, Map<String, Object> args) {
        var page =
                assets.search(
                        scope,
                        (List<String>) args.get(ASSET_TYPES),
                        (String) args.get(KEYWORD),
                        (String) args.get(ACCESS),
                        limit(args),
                        (String) args.get(CURSOR));
        var result = new LinkedHashMap<String, Object>();
        result.put(ITEMS, page.items());
        result.put(NEXT, page.nextCursor());
        return result;
    }

    private Map<String, Object> search(Scope scope, Map<String, Object> args) {
        String keyword = (String) args.get(KEYWORD);
        int limit = ((Number) args.getOrDefault(LIMIT, 20)).intValue();
        var page =
                ownership.history(
                        scope.environmentId(),
                        (String) args.get(CURSOR),
                        remote -> {
                            var found =
                                    gateway.searchCatalog(
                                            scope.buildId(),
                                            new CatalogSearch(
                                                    keyword, null, METRIC, remote, limit));
                            return new TenantAssets.Page<>(found.items(), found.nextCursor());
                        },
                        item -> true,
                        SEARCH,
                        scope.buildId().toString(),
                        keyword);
        var result = new LinkedHashMap<String, Object>();
        result.put(ITEMS, page.items().stream().map(MetricMcpTools::summary).toList());
        result.put(NEXT, page.nextCursor());
        return result;
    }

    private static Map<String, Object> summary(ResourceSummary item) {
        if (!METRIC.equals(item.resourceType())) throw new IllegalStateException("返回了不同类型的资源");
        var result = new LinkedHashMap<String, Object>();
        result.put(ID, item.resourceId());
        result.put(QUERY_NAME, item.name());
        result.put(LABEL, item.label());
        result.put(DESCRIPTION, item.description());
        return result;
    }

    private Map<String, Object> definition(Scope scope, String id) {
        var exact =
                gateway.searchCatalog(scope.buildId(), new CatalogSearch(null, id, METRIC, null, 1))
                        .items();
        if (exact.isEmpty()) throw new NoSuchElementException();
        var item = exact.getFirst();
        if (exact.size() != 1 || !id.equals(item.resourceId()) || item.queryNameUnique() == null)
            throw new IllegalStateException("指标身份或名称唯一性未经核实");
        var detail = gateway.resource(scope.buildId(), id);
        if (!scope.buildId().equals(detail.buildId())) throw QueryEnvironmentResolver.changed();
        var node = detail.resource();
        if (!id.equals(detail.resourceId())
                || !id.equals(node.get(NATIVE_ID))
                || !METRIC.equals(node.get(RESOURCE_TYPE))
                || !item.name().equals(node.get(NAME)))
            throw new IllegalStateException("原生资源身份不一致");
        var result = summary(item);
        result.put(UNIQUE, item.queryNameUnique());
        result.put(METRIC_TYPE, node.get(TYPE));
        // 只返回固定节点中声明的类型参数和过滤条件；不传输源码，也不推导单位。
        var definition = new LinkedHashMap<String, Object>();
        if (node.get(PARAMS) instanceof Map<?, ?> params)
            params.forEach((key, value) -> definition.put((String) key, value));
        if (node.get(FILTER) != null) definition.put(FILTER, node.get(FILTER));
        result.put(BODY, definition.isEmpty() ? null : definition);
        Object unit = node.get(UNIT);
        if (unit == null && node.get(META) instanceof Map<?, ?> meta) unit = meta.get(UNIT);
        if (unit == null
                && node.get(CONFIG) instanceof Map<?, ?> config
                && config.get(META) instanceof Map<?, ?> meta) unit = meta.get(UNIT);
        result.put(UNIT, unit instanceof String ? unit : null);
        return result;
    }

    private Map<String, Object> readResourceSource(Scope scope, String id, int offset) {
        // 同一环境的资源源码沿用部署和租户校验，文件原文与查询授权独立。
        var detail = gateway.resource(scope.buildId(), id);
        if (!scope.buildId().equals(detail.buildId())) throw QueryEnvironmentResolver.changed();
        if (!id.equals(detail.resourceId())) throw new IllegalStateException("原生资源身份不一致");
        var result = new LinkedHashMap<String, Object>();
        result.put(ID, id);
        var source = detail.source();
        result.put(SOURCE_VIEW, null);
        if (source == null) return result;

        // 码点偏移可直接用于下一次请求，不截断补充平面字符。
        String content = source.content();
        int total = content.codePointCount(0, content.length());
        if (offset < 0 || offset > total) throw new IllegalArgumentException("源码偏移量超出范围");
        int points = Math.min(SOURCE_PAGE_SIZE, total - offset);
        int start = content.offsetByCodePoints(0, offset);
        int end = content.offsetByCodePoints(start, points);
        var page = new LinkedHashMap<String, Object>();
        page.put(PATH, source.path());
        page.put(CONTENT, content.substring(start, end));
        page.put(NEXT_OFFSET, offset + points < total ? offset + points : null);
        result.put(SOURCE_VIEW, page);
        return result;
    }

    private Map<String, Object> dimensions(Scope scope, Map<String, Object> args) {
        var input =
                JSON.convertValue(
                        Map.of(METRICS, args.get(METRICS)), AvailableDimensionsRequest.class);
        var found = access.dimensionChoices(scope.buildId(), input);
        if (!scope.buildId().equals(found.buildId())) throw QueryEnvironmentResolver.changed();
        if (!new HashSet<>(found.metrics()).equals(new HashSet<>(input.metrics())))
            throw new IllegalStateException("维度上下文不一致");
        var options =
                found.dimensions().stream()
                        .map(
                                option -> {
                                    // 保留缺失字段和显式 null 的区别，只公开客户端契约中的维度属性。
                                    var fields = new LinkedHashMap<>(option);
                                    fields.keySet().retainAll(DIMENSION_FIELDS);
                                    return fields;
                                })
                        .toList();
        return new LinkedHashMap<>(Map.of(METRICS, found.metrics(), OPTIONS, options));
    }

    private Map<String, Object> query(Scope scope, Map<String, Object> args, boolean values) {
        var body = new LinkedHashMap<>(args);
        body.remove(ENV);
        body.remove(EXPECTED);
        body.putIfAbsent(MODE, values ? QueryMode.DIMENSION_VALUES.name() : QueryMode.QUERY.name());
        body.putIfAbsent(LIMIT, 1000);
        // 时间偏移必须保留到上游，不允许宽松字符解析把本地日期当作指定时刻。
        for (var field : List.of(START, END)) {
            if (body.get(field) instanceof String date) {
                try {
                    OffsetDateTime.parse(date);
                } catch (DateTimeParseException invalid) {
                    throw new IllegalArgumentException("时间格式无效", invalid);
                }
            }
        }
        var execution = queries.submit(scope.buildId(), JSON.writeValueAsString(body));
        var page = execution.result();
        if (!scope.buildId().equals(page.buildId())) throw QueryEnvironmentResolver.changed();
        if (page.mode() != execution.appliedQuery().mode()
                || !Objects.equals(scope.businessTimezone(), page.businessTimezone()))
            throw new IllegalStateException("查询回执与已提交请求不一致");
        var result = new LinkedHashMap<String, Object>();
        result.put(RANGE, page.normalizedTimeRange());
        if (values) {
            result.put(OPTION, execution.appliedQuery().dimensionOptionId());
        } else {
            result.put(MODE, page.mode().name());
            result.put(SHA, page.commitSha());
            result.put(APPLIED, JSON.convertValue(execution.appliedQuery(), Map.class));
        }
        if (page.mode() == QueryMode.EXPLAIN) result.put(SQL, page.sql());
        else {
            result.put(COLUMNS, page.columns());
            result.put(ROWS, page.rows());
            result.put(TRUNCATED, page.resultTruncated());
        }
        return result;
    }
}
