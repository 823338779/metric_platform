package com.metricplatform.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** 稳定数据集身份及对应策略记录。 */
@Getter
@Setter
@TableName("dataset_column_denial")
public class DatasetColumnDenialEntity extends BaseEntity {
    /** 稳定数据集身份。 */
    private UUID assetId;
    /** 禁止使用该列的账号。 */
    private UUID accountId;
    /** 精确物理列名。 */
    private String columnName;
    /** 配置时的物理列类型。 */
    private String columnType;
}
