package com.metricplatform.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;

@SpringBootTest(properties = "metric-platform.operations.token=fixture-only")
@AutoConfigureMockMvc
class TenantAccountApiTest {
    @DynamicPropertySource
    static void isolatedRedis(DynamicPropertyRegistry registry) {
        var redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        redis.start();
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
    }

    @Autowired MockMvc mvc;
    @Autowired StringRedisTemplate redis;
    @Autowired PlatformIdentityRepository identities;
    private static final String ACCOUNTS = "/api/v1/tenant/accounts", LOGIN = "/api/v1/auth/token";
    private static final String TOKEN_TENANT_FIELD = "tenant_id";

    @Test
    void managerCreatesReaderWhoseSessionCannotCreateAccounts() throws Exception {
        String manager = account();
        String tenant =
                new ObjectMapper()
                        .readTree(
                                mvc.perform(
                                                post("/api/ops/tenants")
                                                        .header(
                                                                "X-Operations-Token",
                                                                "fixture-only")
                                                        .contentType("application/json")
                                                        .content(manager))
                                        .andExpect(status().isCreated())
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .get("tenant_id")
                        .asText();
        String managerToken = login(manager, tenant, "TENANT_MANAGER");
        // 运维请求即使同时携带有效业务令牌，仍按独立凭据开通新租户。
        String otherManager = account();
        mvc.perform(
                        post("/api/ops/tenants")
                                .header("Authorization", managerToken)
                                .header("X-Operations-Token", "fixture-only")
                                .contentType("application/json")
                                .content(otherManager))
                .andExpect(status().isCreated());
        String otherName = new ObjectMapper().readTree(otherManager).get("username").asText();
        UUID otherId;
        try (var scope = TenantScope.open(identities.findLoginTenant(otherName))) {
            otherId = identities.findByUsername(otherName).id();
        }
        mvc.perform(
                        post(ACCOUNTS + "/" + otherId + "/agent-tokens")
                                .header("Authorization", managerToken)
                                .contentType("application/json")
                                .content("{\"name\":\"agent\"}"))
                .andExpect(status().isNotFound());
        String reader = account();
        mvc.perform(
                        post(ACCOUNTS)
                                .header("Authorization", managerToken)
                                .contentType("application/json")
                                .content(reader))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("READ_ONLY"));
        String readerToken = login(reader, tenant, "READ_ONLY");
        // 属性按账号维护并保留前导零，读者不能自行扩大门店范围。
        String readerId =
                new ObjectMapper()
                        .readTree(
                                mvc.perform(
                                                get("/api/v1/auth/me")
                                                        .header("Authorization", readerToken))
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .get("identityId")
                        .asText();
        String attrs = ACCOUNTS + "/" + readerId + "/attributes";
        String values = "{\"departmentIds\":[],\"storeIds\":[\"001\"]}";
        mvc.perform(
                        put(attrs)
                                .header("Authorization", managerToken)
                                .contentType("application/json")
                                .content(values))
                .andExpect(status().isOk());
        mvc.perform(get(attrs).header("Authorization", managerToken))
                .andExpect(jsonPath("$.storeIds[0]").value("001"));
        mvc.perform(
                        put(attrs)
                                .header("Authorization", readerToken)
                                .contentType("application/json")
                                .content(values))
                .andExpect(status().isForbidden());
        mvc.perform(
                        post(ACCOUNTS)
                                .header("Authorization", readerToken)
                                .contentType("application/json")
                                .content(account()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/auth/me").header("Authorization", readerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant_id").value(tenant));

        // 升级前 Redis 未记录签发租户的令牌按账号定位；显式租户与账号不同时立即拒绝。
        String digest =
                HexFormat.of()
                        .formatHex(
                                MessageDigest.getInstance("SHA-256")
                                        .digest(
                                                readerToken
                                                        .substring("Bearer ".length())
                                                        .getBytes(StandardCharsets.UTF_8)));
        String key = "metric-platform:auth-token:" + digest;
        assertThat(redis.opsForHash().get(key, TOKEN_TENANT_FIELD)).isEqualTo(tenant);
        redis.opsForHash().delete(key, TOKEN_TENANT_FIELD);
        mvc.perform(get("/api/v1/auth/me").header("Authorization", readerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant_id").value(tenant));
        redis.opsForHash()
                .put(key, TOKEN_TENANT_FIELD, tenant.equals("tn_99999") ? "tn_99998" : "tn_99999");
        mvc.perform(get("/api/v1/auth/me").header("Authorization", readerToken))
                .andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staticCredentialCanBeUsedRepeatedlyAndRevokedWithRedisEnabled(boolean forSelf)
            throws Exception {
        String manager = account();
        ObjectMapper json = new ObjectMapper();
        String tenant =
                json.readTree(
                                mvc.perform(
                                                post("/api/ops/tenants")
                                                        .header(
                                                                "X-Operations-Token",
                                                                "fixture-only")
                                                        .contentType("application/json")
                                                        .content(manager))
                                        .andExpect(status().isCreated())
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .get("tenant_id")
                        .asText();
        String authorization = login(manager, tenant, "TENANT_MANAGER");
        var targetRequest =
                forSelf
                        ? get("/api/v1/auth/me")
                        : post(ACCOUNTS).contentType("application/json").content(account());
        String targetId =
                json.readTree(
                                mvc.perform(targetRequest.header("Authorization", authorization))
                                        .andExpect(status().is(forSelf ? 200 : 201))
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .get("identityId")
                        .asText();
        String path = ACCOUNTS + "/" + targetId + "/agent-tokens";
        mvc.perform(
                        post(path)
                                .header("Authorization", authorization)
                                .contentType("application/json")
                                .content(
                                        "{\"name\":\"past\",\"expiresAt\":\"2000-01-01T00:00:00Z\"}"))
                .andExpect(status().isBadRequest());
        var issued =
                json.readTree(
                        mvc.perform(
                                        post(path)
                                                .header("Authorization", authorization)
                                                .contentType("application/json")
                                                .content("{\"name\":\"agent\",\"expiresAt\":null}"))
                                .andExpect(status().isCreated())
                                .andExpect(header().string("Cache-Control", "no-store"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        String token = issued.get("accessToken").asText();
        String credentialId = issued.path("token").path("id").asText();
        assertThat(token).startsWith("mpat_");
        String bearer = "Bearer " + token;
        mvc.perform(get("/api/v1/auth/me").header("Authorization", bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.identityId").value(targetId))
                .andExpect(jsonPath("$.role").value(forSelf ? "TENANT_MANAGER" : "READ_ONLY"))
                .andExpect(jsonPath("$.credential.type").value("AGENT_ACCESS"))
                .andExpect(jsonPath("$.credential.id").value(credentialId));
        mvc.perform(get("/api/v1/auth/me").header("Authorization", bearer))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/assets").header("Authorization", bearer))
                .andExpect(status().isForbidden());
        mvc.perform(
                        post(path)
                                .header("Authorization", bearer)
                                .contentType("application/json")
                                .content("{\"name\":\"another\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get(path).header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(credentialId))
                .andExpect(jsonPath("$[0].accessToken").doesNotExist());
        mvc.perform(delete(path + "/" + credentialId).header("Authorization", authorization))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/auth/me").header("Authorization", bearer))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete(path + "/" + credentialId).header("Authorization", authorization))
                .andExpect(status().isNoContent());

        // 通过可控的查询时间验证到期边界，避免等待系统时钟。
        Instant expiry = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        var finite =
                json.readTree(
                        mvc.perform(
                                        post(path)
                                                .header("Authorization", authorization)
                                                .contentType("application/json")
                                                .content(
                                                        json.createObjectNode()
                                                                .put("name", "finite")
                                                                .put("expiresAt", expiry.toString())
                                                                .toString()))
                                .andExpect(status().isCreated())
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        String digest =
                HexFormat.of()
                        .formatHex(
                                MessageDigest.getInstance("SHA-256")
                                        .digest(
                                                finite.path("accessToken")
                                                        .asText()
                                                        .getBytes(StandardCharsets.UTF_8)));
        assertThat(identities.findAgentTokenTenant(digest, expiry.minusSeconds(1)))
                .isEqualTo(tenant);
        assertThat(identities.findAgentTokenTenant(digest, expiry)).isNull();
        try (TenantScope scope = TenantScope.open(tenant)) {
            assertThat(identities.findAgentToken(digest, expiry.minusSeconds(1))).isNotNull();
            assertThat(identities.findAgentToken(digest, expiry)).isNull();
        }
    }

    private String login(String body, String tenant, String role) throws Exception {
        String response =
                mvc.perform(post(LOGIN).contentType("application/json").content(body))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.identity.tenant_id").value(tenant))
                        .andExpect(jsonPath("$.identity.role").value(role))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        return "Bearer " + new ObjectMapper().readTree(response).get("accessToken").asText();
    }

    private String account() {
        return "{\"username\":\"" + UUID.randomUUID() + "\",\"password\":\"fixture-password\"}";
    }
}
