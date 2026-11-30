package com.metricplatform.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.metricplatform.identity.PlatformIdentityRepository.CredentialType;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("platform_access_token")
public class PlatformAccessTokenEntity extends BaseEntity {
    @TableId private UUID id;
    private String tokenHash;
    private UUID identityId;
    private long authVersion;
    private Instant issuedAt;
    private Instant expiresAt;
    private Instant revokedAt;
    /** 区分网页登录与持久化 Agent 访问凭据。 */
    private CredentialType credentialType;
    /** 租户管理者签发 Agent 凭据时填写的名称。 */
    private String name;
}
