package com.metricplatform.identity.api;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.metricplatform.identity.PlatformIdentityRepository.CredentialType;
import com.metricplatform.security.PlatformPrincipal;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

public final class IdentityDtos {
    private IdentityDtos() {}

    public record AuthTokenRequest(
            @NotBlank String username, @NotBlank @Size(max = 1024) String password) {}

    public record IdentitySummary(
            UUID identityId,
            String subject,
            String displayName,
            long authVersion,
            /** 登录账号所属租户。 */
            String tenant_id,
            /** 当前账号在该租户内的角色。 */
            PlatformPrincipal.Role role) {}

    /** 持有者可核对凭据类型和到期策略。 */
    public record CredentialSummary(CredentialType type, UUID id, Instant expiresAt) {}

    /** 将静态凭据元数据附在原身份字段旁，保留登录响应的数据结构。 */
    public record AgentIdentity(
            @JsonUnwrapped IdentitySummary identity, CredentialSummary credential) {}

    public record AuthTokenResponse(
            String accessToken, String tokenType, long expiresIn, IdentitySummary identity) {}
}
