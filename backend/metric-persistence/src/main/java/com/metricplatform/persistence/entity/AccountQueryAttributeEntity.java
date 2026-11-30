package com.metricplatform.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/** 属性所属账号及对应策略记录。 */
@Getter
@Setter
@TableName("account_query_attribute")
public class AccountQueryAttributeEntity extends BaseEntity {
    /** 属性所属账号。 */
    private UUID userId;
    /** 部门或门店集合。 */
    private String attribute;
    /** 保留前导零的原始属性值。 */
    private String value;
}
