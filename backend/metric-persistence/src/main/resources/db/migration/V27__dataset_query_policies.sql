-- 权限数据按租户外键约束，事务内以账号或数据集为单位整体替换。
CREATE TABLE account_query_attribute (
    tenant_id varchar(8) NOT NULL REFERENCES platform_tenant(tenant_id),
    user_id uuid NOT NULL, attribute text NOT NULL CHECK (attribute IN ('DEPARTMENT_IDS','STORE_IDS')), value text NOT NULL,
    PRIMARY KEY (tenant_id, user_id, attribute, value),
    FOREIGN KEY (tenant_id,user_id) REFERENCES platform_user(tenant_id,id)
);
COMMENT ON COLUMN account_query_attribute.tenant_id IS '账号与数据集共同的租户归属';
COMMENT ON COLUMN account_query_attribute.user_id IS '属性所属账号';
COMMENT ON COLUMN account_query_attribute.attribute IS '部门或门店集合';
COMMENT ON COLUMN account_query_attribute.value IS '保留前导零的原始属性值';

CREATE TABLE dataset_row_condition (
    tenant_id varchar(8) NOT NULL REFERENCES platform_tenant(tenant_id),
    asset_id uuid NOT NULL, column_name text NOT NULL, column_type text NOT NULL, attribute text NOT NULL CHECK (attribute IN ('DEPARTMENT_IDS','STORE_IDS')),
    PRIMARY KEY (tenant_id, asset_id, column_name),
    FOREIGN KEY (tenant_id,asset_id) REFERENCES deployed_asset(tenant_id,asset_id)
);
COMMENT ON COLUMN dataset_row_condition.tenant_id IS '账号与数据集共同的租户归属';
COMMENT ON COLUMN dataset_row_condition.asset_id IS '稳定数据集身份';
COMMENT ON COLUMN dataset_row_condition.column_name IS '精确物理列名';
COMMENT ON COLUMN dataset_row_condition.column_type IS '配置时的物理列类型';
COMMENT ON COLUMN dataset_row_condition.attribute IS '账号属性集合';

CREATE TABLE dataset_column_denial (
    tenant_id varchar(8) NOT NULL REFERENCES platform_tenant(tenant_id),
    asset_id uuid NOT NULL, account_id uuid NOT NULL, column_name text NOT NULL, column_type text NOT NULL,
    PRIMARY KEY (tenant_id, asset_id, account_id, column_name),
    FOREIGN KEY (tenant_id,asset_id) REFERENCES deployed_asset(tenant_id,asset_id),
    FOREIGN KEY (tenant_id,account_id) REFERENCES platform_user(tenant_id,id)
);
COMMENT ON COLUMN dataset_column_denial.tenant_id IS '账号与数据集共同的租户归属';
COMMENT ON COLUMN dataset_column_denial.asset_id IS '稳定数据集身份';
COMMENT ON COLUMN dataset_column_denial.account_id IS '禁止使用该列的账号';
COMMENT ON COLUMN dataset_column_denial.column_name IS '精确物理列名';
COMMENT ON COLUMN dataset_column_denial.column_type IS '配置时的物理列类型';

-- 保持与其它业务表相同的租户不可变及审计字段约束。
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['account_query_attribute','dataset_row_condition','dataset_column_denial'] LOOP
        EXECUTE format('ALTER TABLE %I ADD created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
            ADD updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
            ADD is_deleted boolean NOT NULL DEFAULT false, ADD deleted_at timestamptz', t);
        EXECUTE format('COMMENT ON COLUMN %I.created_at IS %L', t, '该条配置首次写入时间');
        EXECUTE format('COMMENT ON COLUMN %I.updated_at IS %L', t, '该条配置最近修改时间');
        EXECUTE format('COMMENT ON COLUMN %I.is_deleted IS %L', t, '该条配置是否已逻辑删除');
        EXECUTE format('COMMENT ON COLUMN %I.deleted_at IS %L', t, '该条配置的逻辑删除时间');
        EXECUTE format('CREATE TRIGGER maintain_audit BEFORE INSERT OR UPDATE ON %I
            FOR EACH ROW EXECUTE FUNCTION maintain_business_audit()', t);
        EXECUTE format('CREATE TRIGGER immutable_tenant BEFORE UPDATE OF tenant_id ON %I FOR EACH ROW
            WHEN (OLD.tenant_id IS DISTINCT FROM NEW.tenant_id) EXECUTE FUNCTION reject_tenant_reassignment()', t);
    END LOOP;
END $$;

-- 历史查询无模式、结果码时保留空值，新受理查询只写入低敏归因字段。
ALTER TABLE query_execution_audit ADD COLUMN query_mode text, ADD COLUMN outcome text;
COMMENT ON TABLE query_execution_audit IS '同步查询执行或拒绝后的平台本地归因';
COMMENT ON COLUMN query_execution_audit.completed_at IS '平台记录本次执行结果的时间';
COMMENT ON COLUMN query_execution_audit.query_mode IS '受理查询的业务模式';
COMMENT ON COLUMN query_execution_audit.outcome IS '执行成功或拒绝的稳定结果码';
