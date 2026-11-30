package com.metricplatform.persistence.store;

import com.metricplatform.catalog.DatasetPolicyRepository;
import com.metricplatform.identity.TenantScope;
import com.metricplatform.persistence.mapper.DatasetPolicyMapper;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 当前租户的策略集合，父记录行锁在服务事务内一直持有到审计落库。 */
@Repository
@RequiredArgsConstructor
public class DatasetPolicyStore implements DatasetPolicyRepository {
    /** 执行权限表的租户查询和全量替换。 */
    private final DatasetPolicyMapper mapper;

    public void requireAccount(UUID account, boolean lock) {
        if (mapper.account(account, lock) == null) throw new NoSuchElementException("账号不存在");
    }

    public void requireDataset(UUID asset, boolean lock) {
        if (mapper.dataset(asset, lock) == null) throw new NoSuchElementException("数据集不存在");
    }

    public List<AttributeValue> attributes(UUID account) {
        return mapper.attributes(account);
    }

    public List<StoredRow> rows(List<UUID> assets) {
        return assets.isEmpty() ? List.of() : mapper.rows(assets);
    }

    public List<StoredDenial> denials(List<UUID> assets, UUID account) {
        return assets.isEmpty() ? List.of() : mapper.denials(assets, account);
    }

    public List<String> unmappedPolicyNames(UUID build, UUID environment, UUID account) {
        return mapper.unmappedPolicyNames(TenantScope.require(), build, environment, account);
    }

    @Transactional
    public void replaceAttributes(UUID account, List<AttributeValue> items) {
        mapper.clearAttributes(account);
        if (!items.isEmpty()) mapper.insertAttributes(TenantScope.require(), account, items);
    }

    @Transactional
    public void replaceRules(UUID asset, List<StoredRow> rows, List<StoredDenial> denials) {
        String tenant = TenantScope.require();
        mapper.clearRows(asset);
        mapper.clearDenials(asset);
        if (!rows.isEmpty()) mapper.insertRows(tenant, rows);
        if (!denials.isEmpty()) mapper.insertDenials(tenant, denials);
    }
}
