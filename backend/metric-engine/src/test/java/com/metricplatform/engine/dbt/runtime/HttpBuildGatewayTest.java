package com.metricplatform.engine.dbt.runtime;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.metricplatform.catalog.BuildContracts.*;
import com.metricplatform.catalog.BuildGateway;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;

class HttpBuildGatewayTest {
    private static final String SERVICE_AUTHENTICATION_FAILED = "SERVICE_AUTHENTICATION_FAILED";
    private static final String CREDENTIAL_ERROR =
            "{\"detail\":{\"code\":\"CREDENTIAL_REQUIRED\",\"message\":\"credential"
                    + " required\",\"retryable\":false}}";

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {401, 403})
    void serviceAuthenticationFailureDoesNotExpirePlatformLogin(int status) throws Exception {
        var server = server(new ArrayList<>(), status, CREDENTIAL_ERROR);
        try {
            assertThatThrownBy(() -> client(server).query(BUILD, null))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> {
                                assertThat(failure.status()).isEqualTo(502);
                                assertThat(failure.error().code())
                                        .isEqualTo(SERVICE_AUTHENTICATION_FAILED);
                                assertThat(failure.error().retryable()).isFalse();
                            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void metricColumnDenialRetainsBusinessStatus() throws Exception {
        var server =
                server(
                        new ArrayList<>(),
                        403,
                        "{\"error\":{\"code\":\"COLUMN_ACCESS_DENIED\",\"message\":\"private"
                            + " detail\",\"retryable\":false}}");
        try {
            var input =
                    mapper.readValue(
                            "{\"mode\":\"QUERY\",\"metrics\":[\"sales\"]}", QueryRequest.class);
            var policy = new DatasetPolicyContext(BUILD, List.of(), List.of());
            assertThatThrownBy(() -> client(server).queryMetrics(BUILD, input, policy))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> {
                                assertThat(failure.status()).isEqualTo(403);
                                assertThat(failure.error().code())
                                        .isEqualTo("COLUMN_ACCESS_DENIED");
                                assertThat(failure.getMessage()).doesNotContain("private detail");
                            });
        } finally {
            server.stop(0);
        }
    }

    private static final UUID BUILD = UUID.fromString("12345678-1234-4234-8234-123456789abc");
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void postsSqlAndBuildScopedPermissionsWithPlatformCredential() throws Exception {
        var paths = new ArrayList<String>();
        var policy =
                new DatasetPolicyContext(
                        BUILD, List.of(), List.of(new ColumnRule("model.orders", List.of("cost"))));
        var envelope =
                new SqlQueryEnvelope(
                        "select store from orders", 10, List.of("model.orders"), policy);
        var result =
                new SqlQueryResult(
                        BUILD,
                        "a".repeat(40),
                        List.of(new SqlColumn("store", "VARCHAR")),
                        List.of(List.of("001")),
                        false);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body =
                new java.util.concurrent.atomic.AtomicReference<
                        com.fasterxml.jackson.databind.JsonNode>();
        server.createContext(
                "/",
                e -> {
                    paths.add(e.getRequestMethod() + " " + e.getRequestURI());
                    paths.add(e.getRequestHeaders().getFirst("Authorization"));
                    body.set(mapper.readTree(e.getRequestBody()));
                    var bytes = mapper.writeValueAsBytes(result);
                    e.sendResponseHeaders(200, bytes.length);
                    try (var out = e.getResponseBody()) {
                        out.write(bytes);
                    }
                });
        server.start();
        try {
            assertThat(client(server).querySql(BUILD, envelope)).isEqualTo(result);
            assertThat(paths)
                    .containsExactly("POST /query/sql?build_id=" + BUILD, "Bearer credential");
            assertThat(body.get())
                    .isEqualTo(
                            mapper.readTree(
                                    """
                                    {"sql":"select store from orders","limit":10,"allowedDatasetNodeIds":["model.orders"],
                                     "policy":{"buildId":"%s","rowRules":[],"columnRules":[{"nodeId":"model.orders","columns":["cost"]}]}}
                                    """
                                            .formatted(BUILD)));
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"COLUMN_ACCESS_DENIED", "DATASET_ACCESS_DENIED"})
    void sqlDenialReturnsOnlyTheFixedDiagnostic(String code) throws Exception {
        var server =
                server(
                        new ArrayList<>(),
                        403,
                        "{\"error\":{\"code\":\"" + code + "\",\"message\":\"private\"}}");
        try {
            var envelope =
                    new SqlQueryEnvelope(
                            "select store from orders",
                            1,
                            List.of("model.orders"),
                            new DatasetPolicyContext(BUILD, List.of(), List.of()));
            assertThatThrownBy(() -> client(server).querySql(BUILD, envelope))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> {
                                assertThat(failure.status()).isEqualTo(403);
                                assertThat(failure.error().code()).isEqualTo(code);
                                assertThat(failure.getMessage()).doesNotContain("private");
                            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deploymentChecksContactGitOnlyOnExplicitRefresh() throws Exception {
        var paths = new ArrayList<String>();
        var upstream = server(paths, 200, "{\"version\":0}");
        try {
            var gateway = client(upstream);
            var key = new DeploymentKey("repo", BUILD, "main");
            assertThat(gateway.current(key).version()).isZero();
            gateway.current(key, true);
            String path =
                    "/deployments/current?repository=repo&branchName=main&environmentId=" + BUILD;
            assertThat(paths)
                    .containsExactly(path + "&refreshSource=false", path + "&refreshSource=true");
        } finally {
            upstream.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "{}",
                "{\"version\":null}",
                "{\"version\":-1}",
                "{\"version\":1.2}",
                "{\"version\":\"0\"}",
                "{\"version\":9223372036854775808}"
            })
    void currentRequiresAnExplicitNonNegativeIntegerVersion(String body) throws Exception {
        var upstream = server(new ArrayList<>(), 200, body);
        try {
            assertThatThrownBy(
                            () ->
                                    client(upstream)
                                            .current(new DeploymentKey("repo", BUILD, "main")))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure ->
                                    assertThat(failure.error().code())
                                            .isEqualTo("INVALID_SERVICE_RESPONSE"));
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void typedHistoryValidatesEveryExecutionSnapshotAgainstTheRequestedEnvironment()
            throws Exception {
        var fixture = mapper.readTree(getClass().getResourceAsStream("/contracts/dbt.json"));
        var page = mapper.createObjectNode();
        var items = page.putArray("items");
        var build = fixture.path("examples").findParent("buildStatus");
        items.add(build);
        var environment = UUID.fromString(build.at("/execution/environmentId").asText());
        var filter = new BuildFilter(environment, "", "feature/a", null, "next page", 3);
        var paths = new ArrayList<String>();
        var valid = server(paths, 200, page.toString());
        try {
            assertThat(client(valid).listBuilds(filter).items())
                    .singleElement()
                    .extracting(BuildView::buildId)
                    .isEqualTo(BUILD);
            assertThat(paths)
                    .containsExactly(
                            "/builds?environmentId="
                                    + environment
                                    + "&repository=&branchName=feature%2Fa&cursor=next%20page&limit=3");
        } finally {
            valid.stop(0);
        }
        var other = (ObjectNode) build.deepCopy();
        items.add(other);
        ((ObjectNode) other.path("execution")).put("environmentId", UUID.randomUUID().toString());
        assertInvalidHistory(page.toString(), filter);
        other.putObject("execution").put("environmentId", environment.toString());
        assertInvalidHistory(page.toString(), filter);
    }

    @Test
    void historyAcceptsServiceSnapshotWithoutPlatformConfigVersion() throws Exception {
        var fixture = mapper.readTree(getClass().getResourceAsStream("/contracts/dbt.json"));
        var build = fixture.path("examples").findParent("buildStatus").deepCopy();
        var execution = (ObjectNode) build.path("execution");
        execution.remove("configVersion");
        var environment = UUID.fromString(execution.required("environmentId").asText());
        var page = mapper.createObjectNode();
        page.putArray("items").add(build);
        var upstream = server(new ArrayList<>(), 200, page.toString());
        try {
            var gateway = client(upstream);
            var filter = new BuildFilter(environment, null, null, null, null, 50);
            assertThat(new HttpEnvironmentBuildGateway(gateway).history(filter).toString())
                    .isEqualTo(page.toString());
            var typed = gateway.listBuilds(filter).items().getFirst();
            assertThat(typed.execution().environmentId()).isEqualTo(environment);
            assertThat(mapper.valueToTree(typed).at("/execution/configVersion").isMissingNode())
                    .isTrue();
        } finally {
            upstream.stop(0);
        }
    }

    private void assertInvalidHistory(String body, BuildFilter filter) throws Exception {
        var server = server(new ArrayList<>(), 200, body);
        try {
            assertThatThrownBy(() -> client(server).listBuilds(filter))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> {
                                assertThat(failure.status()).isEqualTo(502);
                                assertThat(failure.error().code())
                                        .isEqualTo("INVALID_SERVICE_RESPONSE");
                            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void v3FailureNeverFallsBack() throws Exception {
        var paths = new ArrayList<String>();
        var server =
                server(
                        paths,
                        410,
                        "{\"code\":\"PHYSICAL_OBJECTS_REMOVED\",\"message\":\"removed\",\"retryable\":false,\"phase\":\"QUERY\",\"buildId\":\""
                                + BUILD
                                + "\"}");
        try {
            assertThatThrownBy(() -> client(server).getBuild(BUILD))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            e -> {
                                assertThat(e.status()).isEqualTo(410);
                                assertThat(e.error().code()).isEqualTo("PHYSICAL_OBJECTS_REMOVED");
                                assertThat(e.error().buildId()).isEqualTo(BUILD);
                            });
            assertThat(paths).containsExactly("/builds/" + BUILD);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void availableDimensionsReturnCompletedResult() throws Exception {
        var paths = new ArrayList<String>();
        var fixture = mapper.readTree(getClass().getResourceAsStream("/contracts/dbt.json"));
        var options = fixture.path("examples");
        String response = null;
        for (var sample : options)
            if (sample.path("model").asText().equals("AvailableDimensionsView")) {
                response = sample.path("value").toString();
                break;
            }
        assertThat(response).isNotNull();
        var server = server(paths, 200, response);
        try {
            var result =
                    client(server)
                            .availableDimensions(
                                    BUILD, new AvailableDimensionsRequest(List.of("revenue")));
            assertThat(result.dimensions()).isNotNull();
            assertThat(result.buildId()).isEqualTo(BUILD);
            assertThat(paths).containsExactly("/query/available-dimensions?build_id=" + BUILD);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void searchUsesSealedBuildAndForwardsExactIdOrEncodedPageFilters() throws Exception {
        var paths = new ArrayList<String>();
        var item = new ResourceSummary("metric.shop.sales", "sales", null, "", "metric", true);
        var next = new CatalogSearchPage(List.of(item), "next+page");
        var server = server(paths, 200, mapper.writeValueAsString(next));
        try {
            var gateway = client(server);
            assertThat(
                            gateway.searchCatalog(
                                    BUILD,
                                    new CatalogSearch(null, item.resourceId(), "metric", null, 1)))
                    .isEqualTo(next);
            gateway.searchCatalog(
                    BUILD, new CatalogSearch("销售 &", null, null, next.nextCursor(), 20));
            String path = "/builds/" + BUILD + "/catalog/search?";
            assertThat(paths)
                    .containsExactly(
                            path + "resourceId=metric.shop.sales&resourceType=metric&limit=1",
                            path + "keyword=%E9%94%80%E5%94%AE%20%26&cursor=next%2Bpage&limit=20");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resourceIdsAreEncodedAsSingleSegment() throws Exception {
        var paths = new ArrayList<String>();
        var server =
                server(
                        paths,
                        200,
                        "{\"buildId\":\""
                                + BUILD
                                + "\",\"resourceId\":\"a/b\",\"resource\":{},\"source\":{\"path\":\"x.yml\",\"content\":\"x\"}}");
        try {
            assertThat(client(server).resource(BUILD, "a/b").source().content()).isEqualTo("x");
            assertThat(paths).containsExactly("/builds/" + BUILD + "/resources/a%2Fb");
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "{\"items\":[null]}",
                "{\"items\":[{}]}",
                "{\"items\":[]}",
                "{\"items\":[{\"resourceId\":\"metric.other\",\"name\":\"sales\",\"resourceType\":\"metric\",\"description\":\"\",\"queryNameUnique\":true}]}",
                "{\"items\":[{\"resourceId\":\"metric.sales\",\"name\":\"sales\",\"resourceType\":\"model\",\"description\":\"\"}]}",
                "{\"items\":[{\"resourceId\":\"metric.sales\",\"name\":\"sales\",\"resourceType\":\"metric\",\"description\":\"\"}]}"
            })
    void rejectsUnusableExactCatalogPages(String body) throws Exception {
        var server = server(new ArrayList<>(), 200, body);
        try {
            var filter = new CatalogSearch(null, "metric.sales", "metric", null, 1);
            assertThatThrownBy(() -> client(server).searchCatalog(BUILD, filter))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure ->
                                    assertThat(failure.error().code())
                                            .isEqualTo("INVALID_SERVICE_RESPONSE"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void timePrecisionAndErrorsRoundTrip() throws Exception {
        var fixture = mapper.readTree(getClass().getResourceAsStream("/contracts/dbt.json"));
        for (var sample : fixture.path("examples")) {
            if (sample.path("model").asText().equals("QueryResult")) {
                var paths = new ArrayList<String>();
                var server = server(paths, 200, sample.path("value").toString());
                try {
                    var page = client(server).query(BUILD, null);
                    assertThat(page.buildId()).isEqualTo(BUILD);
                    assertThat(mapper.valueToTree(page).path("rows"))
                            .isEqualTo(sample.path("value").path("rows"));
                    assertThat(page.businessTimezone())
                            .isEqualTo(sample.path("value").path("businessTimezone").asText());
                } finally {
                    server.stop(0);
                }
            }
        }
    }

    @Test
    void rejectsUnexpectedBuildIdentityAndAsyncOptionsAlias() throws Exception {
        var paths = new ArrayList<String>();
        var server = server(paths, 200, "{\"buildId\":\"" + UUID.randomUUID() + "\"}");
        try {
            assertThatThrownBy(() -> client(server).getBuild(BUILD))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class, e -> assertThat(e.status()).isEqualTo(502));
        } finally {
            server.stop(0);
        }
        var sync =
                server(
                        new ArrayList<>(),
                        202,
                        "{\"optionsTaskId\":\""
                                + UUID.randomUUID()
                                + "\",\"buildId\":\""
                                + BUILD
                                + "\",\"state\":\"SUCCEEDED\",\"metrics\":[\"revenue\"],\"options\":[]}");
        try {
            assertThatThrownBy(
                            () ->
                                    client(sync)
                                            .availableDimensions(
                                                    BUILD,
                                                    new AvailableDimensionsRequest(
                                                            List.of("revenue"))))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class, e -> assertThat(e.status()).isEqualTo(502));
        } finally {
            sync.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(QueryMode.class)
    void querySubmissionReturnsCompleteFirstPage(QueryMode mode) throws Exception {
        var fixture = mapper.readTree(getClass().getResourceAsStream("/contracts/dbt.json"));
        var sample =
                java.util.stream.StreamSupport.stream(fixture.path("examples").spliterator(), false)
                        .filter(value -> value.path("model").asText().equals("QueryResult"))
                        .findFirst()
                        .orElseThrow();
        var response = sample.path("value").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) response).put("mode", mode.name());
        if (mode == QueryMode.EXPLAIN) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) response).put("sql", "select 1");
            ((com.fasterxml.jackson.databind.node.ObjectNode) response)
                    .remove(List.of("columns", "rows", "resultTruncated"));
        }
        var server = server(new ArrayList<>(), 200, response.toString());
        try {
            var request =
                    new QueryRequest(
                            mode,
                            List.of("revenue"),
                            List.of(),
                            List.of(),
                            null,
                            null,
                            List.of(),
                            100,
                            null,
                            null);
            var gateway = client(server);
            var result =
                    mode == QueryMode.QUERY
                            ? gateway.queryMetrics(
                                    BUILD,
                                    request,
                                    new DatasetPolicyContext(BUILD, List.of(), List.of()))
                            : gateway.query(BUILD, request);
            assertThat(result.buildId()).isEqualTo(BUILD);
            if (mode == QueryMode.EXPLAIN) assertThat(result.sql()).isEqualTo("select 1");
            else
                assertThat(mapper.valueToTree(result).path("rows"))
                        .isEqualTo(response.path("rows"));
            assertThat(result.mode()).isEqualTo(mode);
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"QUEUED", "RUNNING", "FAILED"})
    void rejectsUnfinishedQueryReturnedAsSuccess(String state) throws Exception {
        var body =
                mapper.writeValueAsString(
                        Map.of("buildId", BUILD, "queryId", UUID.randomUUID(), "state", state));
        var server = server(new ArrayList<>(), 200, body);
        try {
            assertThatThrownBy(() -> client(server).query(BUILD, null))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> assertThat(failure.status()).isEqualTo(502));
        } finally {
            server.stop(0);
        }
    }

    private HttpBuildGateway client(HttpServer server) {
        return new HttpBuildGateway(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Duration.ofSeconds(2),
                "credential");
    }

    @Test
    void preservesStandardFastApiValidationStatusWithoutExposingInput() throws Exception {
        var server =
                server(
                        new ArrayList<>(),
                        422,
                        """
                        {"detail":[{"type":"less_than_equal","loc":["query","limit"],
                        "msg":"Input should be less than or equal to 200","input":"private-input","ctx":{"le":200}}]}
                        """);
        try {
            assertThatThrownBy(() -> client(server).query(BUILD, null))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> {
                                assertThat(failure.status()).isEqualTo(422);
                                assertThat(failure.error().code())
                                        .isEqualTo("REQUEST_VALIDATION_ERROR");
                                assertThat(failure.error().message())
                                        .doesNotContain("private-input");
                                assertThat(failure.error().retryable()).isFalse();
                            });
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "422,INVALID_REQUEST",
        "410,PHYSICAL_OBJECTS_REMOVED",
        "503,STORAGE_UNAVAILABLE"
    })
    void preservesActualServiceErrorEnvelope(int status, String code) throws Exception {
        var server =
                server(
                        new ArrayList<>(),
                        status,
                        mapper.writeValueAsString(
                                Map.of(
                                        "error",
                                        Map.of(
                                                "code",
                                                code,
                                                "message",
                                                "diagnostic",
                                                "retryable",
                                                status == 503))));
        try {
            assertThatThrownBy(() -> client(server).query(BUILD, null))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> {
                                assertThat(failure.status()).isEqualTo(status);
                                assertThat(failure.error().code()).isEqualTo(code);
                                assertThat(failure.error().retryable()).isEqualTo(status == 503);
                            });
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "{}",
                "{\"error\":null}",
                "{\"error\":{\"code\":\"BROKEN\"}}",
                "{\"detail\":[{\"unexpected\":true}]}"
            })
    void rejectsMalformedErrorResponse(String body) throws Exception {
        var server = server(new ArrayList<>(), 422, body);
        try {
            assertThatThrownBy(() -> client(server).query(BUILD, null))
                    .isInstanceOfSatisfying(
                            BuildGateway.Failure.class,
                            failure -> assertThat(failure.status()).isEqualTo(502));
        } finally {
            server.stop(0);
        }
    }

    private HttpServer server(List<String> paths, int status, String body) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                e -> {
                    paths.add(e.getRequestURI().toASCIIString());
                    assertThat(e.getRequestHeaders().getFirst("Authorization"))
                            .isEqualTo("Bearer credential");
                    byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    e.sendResponseHeaders(status, bytes.length);
                    try (var out = e.getResponseBody()) {
                        out.write(bytes);
                    }
                });
        server.start();
        return server;
    }
}
