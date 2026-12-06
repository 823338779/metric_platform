package com.metricplatform.identity;

import com.metricplatform.identity.PlatformIdentityRepository.AgentCredential;
import com.metricplatform.identity.PlatformIdentityRepository.User;
import com.metricplatform.identity.auth.PlatformAuthenticationService;
import com.metricplatform.security.PlatformPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 管理已验证租户内的静态访问凭据。 */
@Service
@RequiredArgsConstructor
public class AgentAccessTokenService {
    private static final String ACTIVE = "ACTIVE",
            RESOURCE = "platform_user",
            SUCCESS = "SUCCEEDED";
    private static final String CREATED = "AGENT_TOKEN_CREATED", REVOKED = "AGENT_TOKEN_REVOKED";
    private static final String CREDENTIAL_DETAIL = "{\"credentialId\":\"%s\"}";

    /** 身份、凭据和审计的事务存储。 */
    private final PlatformIdentityRepository identities;

    /** 使用与登录相同的安全随机源和摘要算法签发凭据。 */
    private final PlatformAuthenticationService authentication;

    /** 统一校验过期时间和审计时间。 */
    private final Clock clock;

    public record Issued(AgentCredential token, String accessToken) {
        private static final String DIAGNOSTIC = "Issued[credentialId=%s]";

        // Spring MVC 调试日志格式化签发回执时只显示凭据 ID。
        @Override
        public String toString() {
            return DIAGNOSTIC.formatted(token.id());
        }
    }

    @Transactional
    public Issued issue(PlatformPrincipal actor, UUID identityId, String name, Instant expiresAt) {
        User user = tokenOwner(actor, identityId);
        if (!ACTIVE.equals(user.status())) throw notFound();
        Instant now = clock.instant();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "到期时间必须晚于当前时间");
        }

        // 令牌与审计同事务保存，响应中的原值仅用于一次性领取。
        AgentCredential credential =
                new AgentCredential(
                        UUID.randomUUID(), identityId, name.strip(), now, expiresAt, null);
        String raw = authentication.createAgentCredential(credential, user.authVersion());
        audit(actor, CREATED, identityId, credential.id());
        return new Issued(credential, raw);
    }

    @Transactional(readOnly = true)
    public List<AgentCredential> list(PlatformPrincipal actor, UUID identityId) {
        tokenOwner(actor, identityId);
        return identities.listAgentCredentials(identityId);
    }

    @Transactional
    public void revoke(PlatformPrincipal actor, UUID identityId, UUID tokenId) {
        tokenOwner(actor, identityId);
        if (identities.findAgentCredential(identityId, tokenId) == null) throw notFound();
        if (identities.revokeAgentCredential(identityId, tokenId, clock.instant())) {
            audit(actor, REVOKED, identityId, tokenId);
        }
    }

    private User tokenOwner(PlatformPrincipal actor, UUID identityId) {
        // 账号存储依赖认证过滤器建立的租户范围。
        actor.requireManager();
        TenantScope.require(actor.tenantId());
        User user = identities.findById(identityId);
        if (user == null
                || (!actor.identityId().equals(identityId)
                        && identities.membership(identityId).manager())) throw notFound();
        return user;
    }

    private void audit(PlatformPrincipal actor, String action, UUID identityId, UUID tokenId) {
        // 审计已生效身份仍指向租户账号，令牌 ID 进入元数据。
        identities.writeAudit(
                actor.identityId().toString(),
                action,
                RESOURCE,
                identityId,
                SUCCESS,
                CREDENTIAL_DETAIL.formatted(tokenId));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "账号或令牌不存在");
    }
}
