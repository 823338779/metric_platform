package com.metricplatform.catalog.api;

import com.metricplatform.catalog.DatasetPolicyService;
import com.metricplatform.catalog.DatasetPolicyService.*;
import com.metricplatform.security.PlatformPrincipal;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 数据集策略全量读写入口。 */
@RestController
@RequiredArgsConstructor
public class DatasetPolicyController {
    private static final String POLICY = "/api/v1/assets/{assetId}/query-policy";

    /** 使用认证身份限定管理范围。 */
    private final DatasetPolicyService service;

    @GetMapping(POLICY)
    public Policy get(
            @AuthenticationPrincipal PlatformPrincipal actor, @PathVariable UUID assetId) {
        return service.get(actor, assetId);
    }

    @PutMapping(POLICY)
    public Policy put(
            @AuthenticationPrincipal PlatformPrincipal actor,
            @PathVariable UUID assetId,
            @RequestBody Replacement input) {
        return service.replace(actor, assetId, input);
    }

    @DeleteMapping(POLICY)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @AuthenticationPrincipal PlatformPrincipal actor, @PathVariable UUID assetId) {
        service.delete(actor, assetId);
    }
}
