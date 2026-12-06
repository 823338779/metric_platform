package com.metricplatform.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.QueryEnvironmentResolver.Scope;
import com.metricplatform.query.QueryService;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 在指定环境的生效构建上执行指标查询。 */
@Service
@RequiredArgsConstructor
public class MetricMcpTools {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private interface OptionalGrain {}

    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .addMixIn(SelectedDimension.class, OptionalGrain.class)
                    .build();

    /** 按环境检验生效构建与业务时区。 */
    private final QueryEnvironmentResolver environments;

    /** REST 和 MCP 共用的受权查询用例。 */
    private final QueryService queries;

    Map<String, Object> queryMetrics(Map<String, Object> args) {
        UUID environment = UUID.fromString((String) args.get("environmentId"));
        String expectedId = (String) args.get("expectedBuildId");
        UUID expected = expectedId == null ? null : UUID.fromString(expectedId);
        var scope = environments.resolve(environment, expected);
        Map<String, Object> result;
        try {
            result = query(scope, args);
        } catch (BuildGateway.Failure failure) {
            // 上游读旧构建时可能先返回产物已清理。先判断是否已换版，再保留原生诊断。
            if (failure.status() == 404
                    || failure.status() == 410
                    || "INVALID_SERVICE_RESPONSE".equals(failure.error().code()))
                environments.resolve(environment, scope.buildId());
            throw failure;
        }
        environments.resolve(environment, scope.buildId());
        result.put("scope", scope);
        return result;
    }

    private Map<String, Object> query(Scope scope, Map<String, Object> args) {
        var body = new LinkedHashMap<>(args);
        body.remove("environmentId");
        body.remove("expectedBuildId");
        body.putIfAbsent("mode", QueryMode.QUERY.name());
        body.putIfAbsent("limit", 1000);
        // 时间偏移必须保留到上游，不允许宽松字符解析把本地日期当作指定时刻。
        for (var field : List.of("startTime", "endTime")) {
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
        result.put("normalizedTimeRange", page.normalizedTimeRange());
        result.put("mode", page.mode().name());
        result.put("commitSha", page.commitSha());
        result.put("appliedQuery", JSON.convertValue(execution.appliedQuery(), Map.class));
        if (page.mode() == QueryMode.EXPLAIN) result.put("sql", page.sql());
        else {
            result.put("columns", page.columns());
            result.put("rows", page.rows());
            result.put("resultTruncated", page.resultTruncated());
        }
        return result;
    }
}
