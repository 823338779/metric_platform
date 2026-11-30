package com.metricplatform.persistence.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.catalog.DatasetPolicyRepository.*;
import com.metricplatform.persistence.entity.DatasetRowConditionEntity;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 单表读写使用租户拦截器，批量插入显式绑定仓储提供的租户。 */
@Mapper
public interface DatasetPolicyMapper extends BaseMapper<DatasetRowConditionEntity> {
    UUID account(UUID account, boolean lock);
    UUID dataset(UUID asset, boolean lock);
    List<AttributeValue> attributes(UUID account);
    List<StoredRow> rows(@Param("assets") List<UUID> assets);
    List<StoredDenial> denials(List<UUID> assets, UUID account);
    @InterceptorIgnore(tenantLine = "true")
    List<String> unmappedPolicyNames(String tenant, UUID build, UUID environment, UUID account);
    void clearAttributes(UUID account);
    void clearRows(UUID asset);
    void clearDenials(UUID asset);
    @InterceptorIgnore(tenantLine = "true")
    void insertAttributes(String tenant, UUID account, List<AttributeValue> items);
    @InterceptorIgnore(tenantLine = "true")
    void insertRows(String tenant, List<StoredRow> items);
    @InterceptorIgnore(tenantLine = "true")
    void insertDenials(String tenant, List<StoredDenial> items);
}
