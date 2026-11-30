package com.metricplatform.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.persistence.entity.QueryExecutionAuditEntity;
import com.metricplatform.query.QueryAuditRepository;

import org.apache.ibatis.annotations.Mapper;

import java.util.UUID;

@Mapper
public interface BuildQueryAuditMapper
        extends BaseMapper<QueryExecutionAuditEntity>, QueryAuditRepository {
    @Override
    default void record(UUID execution, UUID build, UUID user, String mode, String outcome) {
        var audit = new QueryExecutionAuditEntity();
        audit.setExecutionId(execution);
        audit.setBuildId(build);
        audit.setUserId(user);
        // 仅保留归因所需的模式和稳定结果，不复制规则、属性或 SQL。
        audit.setQueryMode(mode);
        audit.setOutcome(outcome);
        insert(audit);
    }
}
