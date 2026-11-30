package com.metricplatform.mcp;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.catalog.*;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.environment.EnvironmentBuildGateway;
import com.metricplatform.query.*;
import com.metricplatform.security.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class MetricMcpQueryTest {
    final UUID env = UUID.randomUUID(), build = UUID.randomUUID(), user = UUID.randomUUID();
    final QueryEnvironmentResolver environments = mock(QueryEnvironmentResolver.class);
    final BuildGateway gateway = mock(BuildGateway.class);
    final AssetAccessService access = mock(AssetAccessService.class);
    final TenantAssets ownership = mock(TenantAssets.class);
    final QueryAuditRepository audit = mock(QueryAuditRepository.class);
    final DatasetPolicyResolver policies = mock(DatasetPolicyResolver.class);
    final MetricMcpTools tools =
            new MetricMcpTools(
                    environments,
                    ownership,
                    gateway,
                    access,
                    new QueryService(
                            gateway,
                            mock(EnvironmentBuildGateway.class),
                            audit,
                            ownership,
                            access,
                            policies),
                    mock(AssetDiscoveryService.class),
                    mock(com.metricplatform.ontology.OntologyDiscoveryService.class));
    final Map<String, Object> args =
            new HashMap<>(
                    Map.of(
                            "environmentId",
                            env.toString(),
                            "expectedBuildId",
                            build.toString(),
                            "metrics",
                            List.of("revenue")));
    final QueryEnvironmentResolver.Scope scope =
            new QueryEnvironmentResolver.Scope(env, "生产", build, "Asia/Shanghai");
    static final ObjectMapper JSON = new ObjectMapper();

    @BeforeEach
    void before() {
        var actor =
                new PlatformPrincipal(
                        user,
                        "qa",
                        "qa",
                        UUID.randomUUID(),
                        1,
                        "tn_00001",
                        PlatformPrincipal.Role.READ_ONLY);
        SecurityContextHolder.getContext()
                .setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        when(policies.resolve(eq(build), any()))
                .thenReturn(new DatasetPolicyContext(build, List.of(), List.of()));
        when(environments.resolve(env, build)).thenReturn(scope);
        when(access.check(eq(build), any())).thenAnswer(i -> i.getArgument(1));
    }

    @AfterEach
    void after() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void deniedAfterDiscoveryDoesNotQuery() {
        doThrow(new SecurityException()).when(access).check(eq(build), any());
        assertThatThrownBy(() -> tools.call("query_metrics", args))
                .isInstanceOfSatisfying(
                        SecurityException.class,
                        e -> assertThat(MetricMcpServer.problem(e).code()).isEqualTo("FORBIDDEN"));
        verifyNoInteractions(gateway);
        verify(audit).record(any(), eq(build), eq(user), eq("QUERY"), eq("DENIED"));
    }

    @Test
    void retainsNativeValueTypes() {
        args.put("dimensionOptionId", "orders__code");
        var rows = List.of(Arrays.<Object>asList("0001", null, "123.456789012345678901", false, 7));
        when(gateway.query(eq(build), any()))
                .thenReturn(
                        new ResultPage(
                                build,
                                QueryMode.DIMENSION_VALUES,
                                "a",
                                scope.businessTimezone(),
                                Map.of(),
                                null,
                                List.of(),
                                rows,
                                true));
        var result = JSON.valueToTree(tools.call("list_dimension_values", args));
        assertThat(result.get("rows")).isEqualTo(JSON.valueToTree(rows));
        assertThat(result.get("resultTruncated").booleanValue()).isTrue();
        verify(audit).record(any(), eq(build), eq(user), eq("DIMENSION_VALUES"), eq("SUCCEEDED"));
    }

    @Test
    void retainsExplicitBindingsAndExactFilterInAppliedQuery() {
        var metrics = List.of("revenue", "orders");
        var precision = new java.math.BigDecimal("123.456789012345678901");
        var groups =
                List.of(
                        Map.of(
                                "name",
                                "region",
                                "bindings",
                                Map.of(
                                        "revenue",
                                        Map.of("optionId", "customer__region"),
                                        "orders",
                                        Map.of("optionId", "shipping__region"))));
        args.put("metrics", metrics);
        args.put("groupBy", groups);
        args.put(
                "filters", List.of(Map.of("optionId", "net", "operator", "=", "value", precision)));
        args.put("orderBy", List.of(Map.of("fieldId", "region", "direction", "DESC")));
        when(gateway.queryMetrics(eq(build), any(), any()))
                .thenReturn(
                        new ResultPage(
                                build,
                                QueryMode.QUERY,
                                null,
                                scope.businessTimezone(),
                                Map.of(),
                                null,
                                List.of(),
                                List.of(),
                                false));
        var value = (Map<?, ?>) tools.call("query_metrics", args);
        var applied = (Map<?, ?>) value.get("appliedQuery");
        assertThat(applied.get("groupBy")).isEqualTo(groups);
        assertThat(applied.get("filters")).isEqualTo(args.get("filters"));
        assertThat(applied.get("orderBy")).isEqualTo(args.get("orderBy"));
        assertThat(applied.get("limit")).isEqualTo(1000);
    }

    @Test
    void discardsResultsAcrossDeploymentSwitch() {
        when(environments.resolve(env, build))
                .thenReturn(scope)
                .thenThrow(QueryEnvironmentResolver.changed());
        when(gateway.queryMetrics(eq(build), any(), any()))
                .thenReturn(
                        new ResultPage(
                                build,
                                QueryMode.QUERY,
                                null,
                                scope.businessTimezone(),
                                Map.of(),
                                null,
                                List.of(),
                                List.of(),
                                false));
        assertThatThrownBy(() -> tools.call("query_metrics", args))
                .isInstanceOfSatisfying(
                        RuntimeException.class,
                        e ->
                                assertThat(MetricMcpServer.problem(e).code())
                                        .isEqualTo("DEPLOYMENT_CHANGED"));
    }

    @Test
    void retainsUpstreamCredentialDiagnosis() {
        var failure =
                new BuildGateway.Failure(
                        502,
                        new ErrorView(
                                "SERVICE_AUTHENTICATION_FAILED", "服务凭据无效", false, null, build));
        when(gateway.queryMetrics(eq(build), any(), any())).thenThrow(failure);
        assertThatThrownBy(() -> tools.call("query_metrics", args))
                .isInstanceOfSatisfying(
                        BuildGateway.Failure.class,
                        e ->
                                assertThat(MetricMcpServer.problem(e).code())
                                        .isEqualTo("SERVICE_AUTHENTICATION_FAILED"));
    }
}
