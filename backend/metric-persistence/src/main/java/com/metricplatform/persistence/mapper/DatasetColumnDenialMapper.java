package com.metricplatform.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.persistence.entity.DatasetColumnDenialEntity;
import org.apache.ibatis.annotations.Mapper;

/** 向元数据工具注册DatasetColumnDenial的租户实体映射。 */
@Mapper
public interface DatasetColumnDenialMapper extends BaseMapper<DatasetColumnDenialEntity> {}
