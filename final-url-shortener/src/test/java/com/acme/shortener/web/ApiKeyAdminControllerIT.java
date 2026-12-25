package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.domain.Role;
import com.acme.shortener.repository.ApiKeyRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.jayway.jsonpath.JsonPath;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

/** REQ-9 / NFR-6: key provisioning and revocation, and only the hash of a key is persisted. */
@ExtendWith(OutputCaptureExtension.class)
class ApiKeyAdminControllerIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    ApiKeyRepository apiKeyRepository;

    @Autowired
    AccountService accountService;

    @Autowired
    ShortenerProperties properties;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Clock clock;

    private String operatorKey;

    @BeforeEach
    void createOperator() {
        operatorKey = apiKeyService.create("ops-team", Role.OPERATOR).plaintext();
    }

    private String createKey(String owner, String role) throws Exception {
        return mockMvc.perform(post("/api/v1/keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"owner\":\"" + owner + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void createReturns201WithPlaintextKeyOnce() throws Exception {
        mockMvc.perform(post("/api/v1/keys")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"owner\":\"team-a\",\"role\":\"CLIENT\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.owner").value("team-a"))
                .andExpect(jsonPath("$.role").value("CLIENT"))
                .andExpect(jsonPath("$.apiKey").value(Matchers.matchesPattern("^[A-Za-z0-9_-]{43}$")));
    }

    @Test
    void createdKeyAuthenticatesWithItsRole() throws Exception {
        String body = createKey("team-ops2", "OPERATOR");
        String apiKey = JsonPath.read(body, "$.apiKey");
        mockMvc.perform(get("/actuator/prometheus").header("X-API-Key", apiKey)).andExpect(status().isOk());
    }

    @Test
    void storedHashDiffersFromPlaintextAndNoColumnContainsIt() throws Exception {
        String body = createKey("team-b", "CLIENT");
        String apiKey = JsonPath.read(body, "$.apiKey");
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();

        String storedHash = jdbc.queryForObject("SELECT key_hash FROM api_keys WHERE id = ?", String.class, id);
        assertThat(storedHash).isNotEqualTo(apiKey)
                .isEqualTo(apiKeyService.hash(apiKey))
                .matches("^[0-9a-f]{64}$");

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM api_keys");
        assertThat(rows).isNotEmpty();
        for (Map<String, Object> row : rows) {
            for (Object value : row.values()) {
                assertThat(String.valueOf(value)).doesNotContain(apiKey);
            }
        }
        List<String> columns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'api_keys'", String.class);
        assertThat(columns).containsExactlyInAnyOrder(
                "id", "key_hash", "owner", "role", "created_at", "revoked_at", "email_hash", "password_hash",
                "session_epoch");
    }

    @Test
    void invalidBodiesGet400ValidationFailed() throws Exception {
        for (String content : new String[] {"{\"owner\":\"\",\"role\":\"CLIENT\"}", "{\"owner\":\"x\"}",
                "{\"owner\":\"x\",\"role\":\"ADMIN\"}", "{\"owner\":\"" + "o".repeat(101) + "\",\"role\":\"CLIENT\"}",
                "not json"}) {
            mockMvc.perform(post("/api/v1/keys")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(content))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }
    }

    @Test
    void revokeReturns204AndSetsRevokedAt() throws Exception {
        long id = ((Number) JsonPath.read(createKey("team-c", "CLIENT"), "$.id")).longValue();

        mockMvc.perform(delete("/api/v1/keys/" + id).header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                .andExpect(status().isNoContent());

        Boolean revoked = jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM api_keys WHERE id = ?", Boolean.class, id);
        assertThat(revoked).isTrue();
    }

    @Test
    void revokeUnknownKeyReturns404KeyNotFound() throws Exception {
        mockMvc.perform(delete("/api/v1/keys/" + Long.MAX_VALUE)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("KEY_NOT_FOUND"));
    }

    @Test
    void bootstrapSeedingIsSkippedWhenKeysExist() {
        String bootstrapKey = "bootstrap-it-" + apiKeyService.generateKey();
        ShortenerProperties withBootstrap = new ShortenerProperties(properties.baseUrl(),
                properties.analyticsSecret(), properties.apiKeyPepper(), bootstrapKey, properties.rateLimit(),
                properties.analytics(), properties.redirectCacheTtl(), properties.reservedAliases(),
                properties.geoip());
        ApiKeyService seeding = new ApiKeyService(apiKeyRepository, withBootstrap);
        long before = apiKeyRepository.count();
        assertThat(before).isPositive();

        seeding.seedBootstrapKey();

        assertThat(apiKeyRepository.count()).isEqualTo(before);
        assertThat(apiKeyRepository.findActiveByHash(seeding.hash(bootstrapKey))).isEmpty();
    }

    // ---- POST /api/v1/keys/{id}/set-password-link (REQ-11, REQ-12, REQ-14) ----

    private long legacyAccountId() {
        return apiKeyService.create("legacy-" + UUID.randomUUID(), Role.CLIENT).key().id();
    }

    private String issue(long id) throws Exception {
        return mockMvc.perform(post("/api/v1/keys/" + id + "/set-password-link")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    private static String tokenOf(String url) {
        return url.substring(url.indexOf("token=") + "token=".length());
    }

    @Test
    void setPasswordLinkReturns201WithUrlAndExpiryIn24Hours() throws Exception {
        long id = legacyAccountId();
        Instant before = clock.instant();

        String body = issue(id);

        String url = JsonPath.read(body, "$.url");
        assertThat(url).contains("/app/set-password?token=");
        assertThat(tokenOf(url)).matches("^[A-Za-z0-9_-]{43}$");
        Instant expiresAt = Instant.parse(JsonPath.read(body, "$.expiresAt"));
        assertThat(Duration.between(before, expiresAt)).isBetween(
                Duration.ofHours(24).minusSeconds(5), Duration.ofHours(24).plusMinutes(1));
        assertThat(body).doesNotContain("apiKey");
    }

    @Test
    void setPasswordLinkWithoutKeyReturns401() throws Exception {
        mockMvc.perform(post("/api/v1/keys/" + legacyAccountId() + "/set-password-link"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void setPasswordLinkWithClientKeyReturns403() throws Exception {
        String clientKey = apiKeyService.create("client-" + UUID.randomUUID(), Role.CLIENT).plaintext();
        mockMvc.perform(post("/api/v1/keys/" + legacyAccountId() + "/set-password-link")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + clientKey))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void setPasswordLinkForUnknownAccountReturns404() throws Exception {
        mockMvc.perform(post("/api/v1/keys/" + Long.MAX_VALUE + "/set-password-link")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("KEY_NOT_FOUND"));
    }

    @Test
    void setPasswordLinkForAccountWithPasswordReturns409() throws Exception {
        ApiKey account = accountService.register(
                "has-password-" + UUID.randomUUID() + "@example.com", "Correct-Horse-Battery-" + UUID.randomUUID());

        mockMvc.perform(post("/api/v1/keys/" + account.id() + "/set-password-link")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PASSWORD_ALREADY_SET"));
    }

    @Test
    void secondLinkInvalidatesTheFirst() throws Exception {
        long id = legacyAccountId();
        String first = tokenOf(JsonPath.read(issue(id), "$.url"));
        String second = tokenOf(JsonPath.read(issue(id), "$.url"));

        assertThat(second).isNotEqualTo(first);
        Integer active = jdbc.queryForObject(
                "SELECT count(*) FROM set_password_tokens WHERE api_key_id = ? AND consumed_at IS NULL",
                Integer.class, id);
        assertThat(active).isEqualTo(1);
        List<String> activeHashes = jdbc.queryForList(
                "SELECT token_hash FROM set_password_tokens WHERE api_key_id = ? AND consumed_at IS NULL",
                String.class, id);
        assertThat(activeHashes).containsExactly(sha256(second));
        assertThat(activeHashes).doesNotContain(sha256(first));
    }

    @Test
    void onlyTheTokenHashIsStored() throws Exception {
        long id = legacyAccountId();
        String token = tokenOf(JsonPath.read(issue(id), "$.url"));

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM set_password_tokens WHERE api_key_id = ?", id);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("token_hash")).isEqualTo(sha256(token));
        for (Object value : rows.get(0).values()) {
            assertThat(String.valueOf(value)).doesNotContain(token);
        }
    }

    @Test
    void tokenIsAbsentFromLogs(CapturedOutput output) throws Exception {
        long id = legacyAccountId();
        String token = tokenOf(JsonPath.read(issue(id), "$.url"));

        assertThat(output.getAll()).contains("Issued set-password link for account id=" + id)
                .doesNotContain(token);
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
