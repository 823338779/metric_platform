-- 登录凭据继续要求到期时间。静态令牌允许管理员显式选择永不过期。
ALTER TABLE platform_access_token
    ADD COLUMN credential_type VARCHAR(20) NOT NULL DEFAULT 'LOGIN',
    ADD COLUMN name VARCHAR(120),
    ALTER COLUMN expires_at DROP NOT NULL,
    ADD CONSTRAINT platform_access_token_credential_type_ck CHECK (
        (credential_type = 'LOGIN' AND expires_at IS NOT NULL)
        OR (credential_type = 'AGENT_ACCESS' AND name IS NOT NULL AND btrim(name) <> '')
    );
COMMENT ON COLUMN platform_access_token.credential_type IS '凭据用途，区分网页登录与 Agent 静态访问';
COMMENT ON COLUMN platform_access_token.name IS '用于识别 Agent 静态访问令牌的名称';
