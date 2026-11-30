package com.metricplatform.identity;

import java.time.Instant;
import java.util.UUID;

/** 认证流程所需的身份持久化端口，不暴露 MyBatis 实体或查询条件。 */
public interface PlatformIdentityRepository {
    /** 登录、锁定和令牌校验使用的账户快照。 */
    record User(
            UUID id,
            String username,
            String displayName,
            String passwordHash,
            String status,
            long authVersion,
            int failedLoginCount,
            Instant lockedUntil) {}

    enum CredentialType { LOGIN, AGENT_ACCESS }

    /** 已确认有效的令牌归属。 */
    record Token(UUID id, UUID identityId, long authVersion, CredentialType credentialType,
                 Instant expiresAt) {
        public Token(UUID id, UUID identityId, long authVersion) {
            this(id, identityId, authVersion, CredentialType.LOGIN, null);
        }
    }

    /** 可由租户管理者查看的凭据元数据。 */
    record AgentCredential(UUID id, UUID identityId, String name,
                           Instant issuedAt, Instant expiresAt, Instant revokedAt) {}

    /** 首次启动时创建的管理员账户字段。 */
    record NewUser(
            UUID id,
            String username,
            String displayName,
            String passwordHash,
            String passwordAlgorithm,
            String status,
            long authVersion,
            Instant passwordChangedAt,
            /** 账号唯一所属租户。 */
            String tenantId) {}

    String createTenant(UUID managerId);

    /** 由唯一管理者引用推导账号在其租户中的权限。 */
    record Membership(String tenantId, boolean manager) {}

    Membership membership(UUID accountId);

    /** 登录前按全局唯一登录名确定所属租户，未知登录名返回 null。 */
    String findLoginTenant(String username);

    User findByUsername(String username);

    User findById(UUID identityId);

    boolean usernameExists(String username);

    void createUser(NewUser user);

    void recordSuccessfulLogin(UUID identityId, Instant now);

    void recordFailedLogin(UUID identityId, int failedCount, Instant lockedUntil);

    void saveToken(
            String tokenHash,
            UUID tokenId,
            UUID identityId,
            long authVersion,
            Instant issuedAt,
            Instant expiresAt);

    /** 认证前仅凭服务端计算的令牌摘要定位签发租户。 */
    String findTokenTenant(String tokenHash, Instant now);

    Token findToken(String tokenHash, Instant now);

    void saveAgentCredential(AgentCredential credential, String tokenHash, long authVersion);
    String findAgentTokenTenant(String tokenHash, Instant now);
    Token findAgentToken(String tokenHash, Instant now);
    java.util.List<AgentCredential> listAgentCredentials(UUID identityId);
    AgentCredential findAgentCredential(UUID identityId, UUID credentialId);
    boolean revokeAgentCredential(UUID identityId, UUID credentialId, Instant revokedAt);

    /** 账号管理操作的目标与受影响身份相同。 */
    default void writeAudit(
            String actorId,
            String action,
            String resourceType,
            UUID resourceId,
            String outcome,
            String detailJson) {
        writeAudit(actorId, resourceId, action, resourceType, resourceId, outcome, detailJson);
    }

    /** 数据集等非账号资源需分别指定生效身份及目标资源。 */
    void writeAudit(
            String actorId,
            UUID effectiveIdentityId,
            String action,
            String resourceType,
            UUID resourceId,
            String outcome,
            String detailJson);
}
