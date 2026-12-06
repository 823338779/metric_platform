package com.metricplatform.identity.api;

import com.metricplatform.identity.AgentAccessTokenService;
import com.metricplatform.identity.PlatformIdentityRepository.AgentCredential;
import com.metricplatform.security.PlatformPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping(AgentAccessTokenController.PATH)
public class AgentAccessTokenController {
    static final String PATH = "/api/v1/tenant/accounts/{userId}/agent-tokens";
    private static final String TOKEN_PATH = "/{tokenId}";

    /** 管理当前租户管理员本人及只读账号的令牌。 */
    private final AgentAccessTokenService service;

    public record Create(@NotBlank @Size(max = 120) String name, Instant expiresAt) {}

    @PostMapping
    public ResponseEntity<AgentAccessTokenService.Issued> issue(
            @AuthenticationPrincipal PlatformPrincipal actor,
            @PathVariable UUID userId,
            @Valid @RequestBody Create input) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(service.issue(actor, userId, input.name(), input.expiresAt()));
    }

    @GetMapping
    public List<AgentCredential> list(
            @AuthenticationPrincipal PlatformPrincipal actor, @PathVariable UUID userId) {
        return service.list(actor, userId);
    }

    @DeleteMapping(TOKEN_PATH)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(
            @AuthenticationPrincipal PlatformPrincipal actor,
            @PathVariable UUID userId,
            @PathVariable UUID tokenId) {
        service.revoke(actor, userId, tokenId);
    }
}
