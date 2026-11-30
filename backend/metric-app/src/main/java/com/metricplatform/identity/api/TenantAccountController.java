package com.metricplatform.identity.api;

import com.metricplatform.identity.TenantAccountService;
import com.metricplatform.identity.TenantAccountService.Attributes;
import com.metricplatform.identity.api.IdentityDtos.*;
import com.metricplatform.security.PlatformPrincipal;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class TenantAccountController {
    private static final String ACCOUNTS = "/api/v1/tenant/accounts";
    private static final String ATTRIBUTES = ACCOUNTS + "/{userId}/attributes";
    private final TenantAccountService service;

    /** 管理者可为自己或本租户的读者配置当前属性。 */
    @GetMapping(ATTRIBUTES)
    public Attributes attributes(
            @AuthenticationPrincipal PlatformPrincipal actor, @PathVariable UUID userId) {
        return service.attributes(actor, userId);
    }

    @PutMapping(ATTRIBUTES)
    public Attributes replaceAttributes(
            @AuthenticationPrincipal PlatformPrincipal actor,
            @PathVariable UUID userId,
            @RequestBody Attributes input) {
        return service.replaceAttributes(actor, userId, input);
    }

    @PostMapping(ACCOUNTS)
    @ResponseStatus(HttpStatus.CREATED)
    public IdentitySummary create(
            @AuthenticationPrincipal PlatformPrincipal actor,
            @Valid @RequestBody AuthTokenRequest input) {
        return service.createReader(actor, input);
    }
}
