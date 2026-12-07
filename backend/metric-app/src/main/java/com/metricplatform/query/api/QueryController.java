package com.metricplatform.query.api;

import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.query.QueryService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 同步查询保留平台登录归因，完整结果由服务返回。 */
@RestController
@RequiredArgsConstructor
@RequestMapping(QueryController.ROOT)
public class QueryController {
    public static final String ROOT = "/api/dbt";
    public static final String SUBMIT = "/builds/{buildId}/queries";
    public static final String SQL = "/builds/{buildId}/sql-queries";

    /** 绑定登录身份的查询用例。 */
    private final QueryService service;

    @PostMapping(QueryController.SUBMIT)
    public ResponseEntity<ResultPage> submit(
            @PathVariable UUID buildId, @RequestBody String request) {
        return ResponseEntity.ok(service.submit(buildId, request).result());
    }

    @PostMapping(QueryController.SQL)
    public SqlQueryResult submitSql(@PathVariable UUID buildId, @RequestBody String request) {
        return service.submitSql(buildId, request);
    }
}
