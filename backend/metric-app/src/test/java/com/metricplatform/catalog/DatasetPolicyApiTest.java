package com.metricplatform.catalog;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.metricplatform.catalog.AssetGrantRepository.Entry;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.identity.*;
import com.metricplatform.identity.api.IdentityDtos.AuthTokenRequest;
import com.metricplatform.identity.auth.PlatformAuthenticationService;
import com.metricplatform.persistence.entity.EventEntity;
import com.metricplatform.persistence.mapper.AuditEventMapper;
import com.metricplatform.security.PlatformPrincipal;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
class DatasetPolicyApiTest {
    private static final String AUTH = "Authorization",
            OWNER = "Bearer manager",
            READER = "Bearer reader",
            FOREIGN = "Bearer foreign",
            JSON = "application/json",
            ORDERS = "orders",
            HISTORICAL_NODE = "model.old.orders",
            NODE = "model.current.orders",
            PRIVATE_NODE = "model.shop.private_orders",
            DATASET = "DATASET",
            METRIC = "METRIC",
            SALES = "sales",
            QUERY = "{\"mode\":\"QUERY\",\"metrics\":[\"sales\"]}",
            STORE = "store",
            COST = "cost",
            VARCHAR = "VARCHAR(16)",
            MONEY = "DECIMAL(16,2)";
    private static final String
            INPUT =
                    """
                    {"buildId":"%s","rowConditions":[{"columnName":"store","attribute":"STORE_IDS"}],
                     "columnDenials":[{"accountId":"%s","columnName":"%s"}]}
                    """,
            ATTRS = "{\"departmentIds\":[],\"storeIds\":[\"%s\"]}";
    @Autowired MockMvc mvc;
    @Autowired AssetGrantRepository assets;
    @Autowired DatasetPolicyResolver resolver;
    @Autowired TenantAccountService accounts;
    @Autowired TenantFixtureMapper tenants;
    @Autowired CatalogFixtureMapper database;
    @Autowired AuditEventMapper events;
    @MockitoBean PlatformAuthenticationService auth;
    @MockitoBean BuildGateway gateway;
    @MockitoBean com.metricplatform.environment.EnvironmentBuildGateway environments;
    private final UUID build = UUID.randomUUID(),
            old = UUID.randomUUID(),
            other = UUID.randomUUID();
    private PlatformPrincipal manager, reader;

    /** 模拟策略解析期间生效部署切换的受信指针。 */
    private DeploymentTargetView pointer;

    private UUID asset, otherAsset;
    private String policy;

    @BeforeEach
    void setup() {
        manager = manager();
        var unrelated = manager();
        var target = new DeploymentKey("repo", UUID.randomUUID(), "main");
        try (var scope = TenantScope.open(manager.tenantId())) {
            reader =
                    new PlatformPrincipal(
                            UUID.randomUUID(),
                            "reader",
                            "reader",
                            null,
                            1,
                            manager.tenantId(),
                            PlatformPrincipal.Role.READ_ONLY);
            database.insertReader(reader.identityId(), "reader");
            asset = register(target, build, NODE);
            assertThat(register(target, old, HISTORICAL_NODE)).isEqualTo(asset);
            otherAsset =
                    register(new DeploymentKey("repo", UUID.randomUUID(), "main"), other, NODE);
        }
        // 服务指针报告当前版本，但旧版本仍可通过授权的固定 buildId 解析。
        pointer = mock(DeploymentTargetView.class);
        when(pointer.environmentId()).thenReturn(target.environmentId());
        when(pointer.repository()).thenReturn(target.repository());
        when(pointer.branchName()).thenReturn(target.branchName());
        when(pointer.activeBuildId()).thenReturn(build);
        when(gateway.current(target)).thenReturn(pointer);
        fields(build, NODE, VARCHAR);
        fields(old, HISTORICAL_NODE, VARCHAR);
        when(auth.authenticate("manager")).thenReturn(manager);
        when(auth.authenticate("reader")).thenReturn(reader);
        when(auth.authenticate("foreign")).thenReturn(unrelated);
        policy = "/api/v1/assets/" + asset + "/query-policy";
    }

    private PlatformPrincipal manager() {
        var tenant =
                accounts.provision(
                        new AuthTokenRequest(UUID.randomUUID().toString(), "fixture-password"));
        try (var scope = TenantScope.open(tenant)) {
            return new PlatformPrincipal(
                    database.managerId(),
                    "manager",
                    "manager",
                    null,
                    1,
                    tenant,
                    PlatformPrincipal.Role.TENANT_MANAGER);
        }
    }

    private UUID register(DeploymentKey target, UUID version, String node) {
        tenants.bindBuild(manager.tenantId(), version, target.environmentId());
        assets.bind(version, target);
        assets.register(
                version,
                target,
                List.of(
                        new Entry(DATASET, node, "", ORDERS, "fqn:shop.orders"),
                        new Entry(
                                DATASET,
                                PRIVATE_NODE,
                                "",
                                "private_orders",
                                "fqn:shop.private_orders"),
                        new Entry(METRIC, "metric.shop.sales", "", SALES, "")));
        return assets.members(version, manager.identityId()).stream()
                .filter(member -> node.equals(member.entry().nodeId()))
                .findFirst()
                .orElseThrow()
                .assetId();
    }

    private void fields(UUID version, String node, String type) {
        when(gateway.resource(version, node))
                .thenReturn(
                        new ResourceView(
                                version, node, Map.of(), null, Map.of(STORE, type, COST, MONEY)));
    }

    private ResultActions save(String token, UUID version, UUID account, String cost)
            throws Exception {
        return mvc.perform(
                put(policy)
                        .header(AUTH, token)
                        .contentType(JSON)
                        .content(INPUT.formatted(version, account, cost)));
    }

    private String attrPath(PlatformPrincipal account) {
        return "/api/v1/tenant/accounts/" + account.identityId() + "/attributes";
    }

    private DatasetPolicyContext resolve(UUID version, PlatformPrincipal account) {
        try (var scope = TenantScope.open(account.tenantId())) {
            return resolver.resolve(version, account);
        }
    }

    private ResultActions sql(String token, UUID version, String body) throws Exception {
        return mvc.perform(
                post("/api/dbt/builds/" + version + "/sql-queries")
                        .header(AUTH, token)
                        .contentType(JSON)
                        .content(body));
    }

    @Test
    void sqlUsesOnlyReadableDatasetsAndTheCallersPolicies() throws Exception {
        String query = "select store from orders";
        String body = "{\"sql\":\"" + query + "\"}";
        sql(FOREIGN, build, body).andExpect(status().isNotFound());
        sql(READER, build, body).andExpect(status().isForbidden());
        try (var scope = TenantScope.open(manager.tenantId())) {
            assertThat(database.auditedUser(build)).isEqualTo(reader.identityId());
            assets.grant(reader.identityId(), asset);
        }
        sql(OWNER, old, body).andExpect(status().isGone());
        verify(gateway, never()).querySql(any(), any());
        save(OWNER, build, reader.identityId(), COST).andExpect(status().isOk());
        var expected = new SqlQueryEnvelope(query, 1000, List.of(NODE), resolve(build, reader));
        assertThat(expected.policy().columnRules())
                .containsExactly(new ColumnRule(NODE, List.of(COST)));
        assertThat(expected.policy().rowRules())
                .containsExactly(new RowRule(NODE, STORE, VARCHAR, "IN", List.of()));
        var result =
                new SqlQueryResult(
                        build,
                        "a".repeat(40),
                        List.of(new SqlColumn(STORE, VARCHAR)),
                        List.of(List.of("001")),
                        false);
        when(gateway.querySql(build, expected)).thenReturn(result);
        sql(READER, build, body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.buildId").value(build.toString()))
                .andExpect(jsonPath("$.commitSha").value(result.commitSha()))
                .andExpect(jsonPath("$.columns[0].name").value(STORE))
                .andExpect(jsonPath("$.columns[0].type").value(VARCHAR))
                .andExpect(jsonPath("$.rows[0][0]").value("001"))
                .andExpect(jsonPath("$.resultTruncated").value(false));
        var managerQuery =
                new SqlQueryEnvelope(
                        query, 1, List.of(NODE, PRIVATE_NODE), resolve(build, manager));
        assertThat(managerQuery.policy().rowRules()).isEqualTo(expected.policy().rowRules());
        when(gateway.querySql(build, managerQuery)).thenReturn(result);
        sql(OWNER, build, "{\"sql\":\"" + query + "\",\"limit\":1}").andExpect(status().isOk());
        verify(gateway).querySql(build, expected);
        verify(gateway).querySql(build, managerQuery);
    }

    @Test
    void sqlRechecksDeploymentAfterResolvingPolicy() throws Exception {
        save(OWNER, build, manager.identityId(), COST).andExpect(status().isOk());
        when(gateway.resource(build, NODE))
                .thenAnswer(
                        call -> {
                            when(pointer.activeBuildId()).thenReturn(old);
                            return new ResourceView(
                                    build,
                                    NODE,
                                    Map.of(),
                                    null,
                                    Map.of(STORE, VARCHAR, COST, MONEY));
                        });
        sql(OWNER, build, "{\"sql\":\"select store from orders\"}").andExpect(status().isGone());
        verify(gateway, never()).querySql(any(), any());
    }

    @Test
    void deploymentSwitchDuringFieldResolutionStopsReaderBeforeExecution() throws Exception {
        save(OWNER, build, reader.identityId(), COST).andExpect(status().isOk());
        try (var scope = TenantScope.open(manager.tenantId())) {
            var metric =
                    assets.members(build, manager.identityId()).stream()
                            .filter(member -> METRIC.equals(member.entry().kind()))
                            .findFirst()
                            .orElseThrow();
            assets.grant(reader.identityId(), metric.assetId());
        }
        // 权限解析已经读取到固定构建的字段，此时另一构建成为当前部署。
        var fixed =
                new ResourceView(build, NODE, Map.of(), null, Map.of(STORE, VARCHAR, COST, MONEY));
        when(gateway.resource(build, NODE))
                .thenAnswer(
                        call -> {
                            when(pointer.activeBuildId()).thenReturn(old);
                            return fixed;
                        });
        clearInvocations(gateway);
        mvc.perform(
                        post("/api/dbt/builds/" + build + "/queries")
                                .header(AUTH, READER)
                                .contentType(JSON)
                                .content(QUERY))
                .andExpect(status().isGone());
        verify(gateway).resource(build, NODE);
        verify(gateway, never()).queryMetrics(any(), any(), any());
    }

    @Test
    void rulesAndAttributesAreAtomicTenantScopedAndEffectiveOnNextQuery() throws Exception {
        mvc.perform(get(policy).header(AUTH, FOREIGN)).andExpect(status().isNotFound());
        mvc.perform(get(attrPath(manager)).header(AUTH, FOREIGN)).andExpect(status().isNotFound());
        mvc.perform(
                        put(attrPath(manager))
                                .header(AUTH, FOREIGN)
                                .contentType(JSON)
                                .content(ATTRS.formatted("101")))
                .andExpect(status().isNotFound());
        save(FOREIGN, build, reader.identityId(), COST).andExpect(status().isNotFound());
        save(READER, build, reader.identityId(), COST).andExpect(status().isForbidden());
        save(OWNER, old, reader.identityId(), COST).andExpect(status().isConflict());
        for (int i = 0; i < 2; i++)
            save(OWNER, build, reader.identityId(), COST)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.columnDenials.length()").value(1));
        save(OWNER, build, reader.identityId(), "missing")
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(get(policy).header(AUTH, OWNER))
                .andExpect(jsonPath("$.columnDenials[0].columnName").value(COST));

        // 账号未单独获准使用订单底表，其行/列规则仍参与查询。
        assertThat(resolve(build, reader).columnRules())
                .containsExactly(new ColumnRule(NODE, List.of(COST)));
        assertThat(resolve(build, manager).rowRules().getFirst().values()).isEmpty();
        for (String value : List.of("001", "103")) {
            mvc.perform(
                            put(attrPath(manager))
                                    .header(AUTH, OWNER)
                                    .contentType(JSON)
                                    .content(ATTRS.formatted(value)))
                    .andExpect(status().isOk());
            var historical = resolve(old, manager);
            assertThat(historical.rowRules())
                    .containsExactly(
                            new RowRule(HISTORICAL_NODE, STORE, VARCHAR, "IN", List.of(value)));
            assertThat(historical.columnRules()).isEmpty();
        }
        assertThat(otherAsset).isNotEqualTo(asset);
        assertThat(resolve(other, reader).rowRules()).isEmpty();
        fields(old, HISTORICAL_NODE, "INT");
        assertThatThrownBy(() -> resolve(old, reader)).isInstanceOf(BuildGateway.Failure.class);
        // 账号属性及原始请求体都不会进入审计记录，资产 UUID 只存入目标资源字段。
        try (var scope = TenantScope.open(manager.tenantId())) {
            var records =
                    events.selectList(
                            Wrappers.<EventEntity>lambdaQuery()
                                    .in(
                                            EventEntity::getResourceId,
                                            List.of(asset, manager.identityId())));
            assertThat(records)
                    .filteredOn(
                            e ->
                                    e.getAction().equals("ACCOUNT_ATTRIBUTES_REPLACED")
                                            || e.getAction().equals("DATASET_POLICY_REPLACED"))
                    .hasSize(4)
                    .allMatch(
                            e ->
                                    "{}".equals(e.getDetailJson())
                                            && manager.identityId()
                                                    .toString()
                                                    .equals(e.getActorId()));
        }
        mvc.perform(delete(policy).header(AUTH, OWNER)).andExpect(status().isNoContent());
        mvc.perform(get(policy).header(AUTH, OWNER))
                .andExpect(jsonPath("$.rowConditions").isEmpty())
                .andExpect(jsonPath("$.columnDenials").isEmpty());
        assertThat(resolve(old, reader).rowRules()).isEmpty();
    }

    @Test
    void integerBoundsAndMissingRegistrationFailBeforeSubmission() throws Exception {
        fields(build, NODE, "TINYINT");
        save(OWNER, build, manager.identityId(), COST).andExpect(status().isOk());
        mvc.perform(
                        put(attrPath(manager))
                                .header(AUTH, OWNER)
                                .contentType(JSON)
                                .content(ATTRS.formatted("-128")))
                .andExpect(status().isOk());
        assertThat(resolve(build, manager).rowRules().getFirst().values())
                .containsExactly(BigInteger.valueOf(-128));
        mvc.perform(
                        put(attrPath(manager))
                                .header(AUTH, OWNER)
                                .contentType(JSON)
                                .content(ATTRS.formatted("128")))
                .andExpect(status().isOk());
        assertThatThrownBy(() -> resolve(build, manager)).isInstanceOf(BuildGateway.Failure.class);
        assertThatThrownBy(() -> resolve(UUID.randomUUID(), manager))
                .isInstanceOf(BuildGateway.Failure.class);
    }
}
