package com.metricplatform.catalog;

import java.util.List;
import java.util.UUID;

/** 所有查询和替换均绑定当前租户，策略存储固定物理列类型。 */
public interface DatasetPolicyRepository {
    enum Attribute { DEPARTMENT_IDS, STORE_IDS }

    record AttributeValue(/** 账号属性类别。 */ Attribute attribute, /** 保留前导零的原始 ID。 */ String value) {}

    record StoredRow(/** 稳定数据集。 */ UUID assetId, /** 精确列名。 */ String columnName,
                     /** 保存时的物理类型。 */ String columnType, /** 值的来源。 */ Attribute attribute) {}

    record StoredDenial(/** 稳定数据集。 */ UUID assetId, /** 被限制账号。 */ UUID accountId,
                        /** 精确列名。 */ String columnName, /** 保存时的物理类型。 */ String columnType) {}

    void requireAccount(UUID account, boolean lock);
    void requireDataset(UUID asset, boolean lock);
    List<AttributeValue> attributes(UUID account);
    void replaceAttributes(UUID account, List<AttributeValue> values);
    List<StoredRow> rows(List<UUID> assets);
    List<StoredDenial> denials(List<UUID> assets, UUID account);
    List<String> unmappedPolicyNames(UUID build, UUID environment, UUID account);
    void replaceRules(UUID asset, List<StoredRow> rows, List<StoredDenial> denials);
}
