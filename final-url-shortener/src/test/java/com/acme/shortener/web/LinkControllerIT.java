package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import com.acme.shortener.service.CodeGenerator;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** REQ-1 to REQ-5: link create, get and delete through the HTTP API, with security filters. */
class LinkControllerIT extends AbstractIntegrationTest {

    private static final String LINKS = "/api/v1/links";

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    ShortenerProperties properties;

    @Autowired
    JdbcTemplate jdbc;

    @MockitoSpyBean
    CodeGenerator codeGenerator;

    private CreatedApiKey owner;
    private CreatedApiKey other;

    @BeforeEach
    void createKeys() {
        owner = apiKeyService.create("link-owner", Role.CLIENT);
        other = apiKeyService.create("link-other", Role.CLIENT);
    }

    // ---------- helpers ----------

    private static String uniqueAlias() {
        return "a-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private static String quote(String value) {
        return "\"" + value + "\"";
    }

    private static MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder request, String key) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + key);
    }

    private ResultActions postLink(String key, String json) throws Exception {
        MockHttpServletRequestBuilder request = post(LINKS).contentType(MediaType.APPLICATION_JSON).content(json);
        return mockMvc.perform(key == null ? request : withKey(request, key));
    }

    private String createLink(String key, String json) throws Exception {
        String body = postLink(key, json).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString();
        return JsonPath.read(body, "$.code");
    }

    private long countLinks() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM links", Long.class);
        return count == null ? 0 : count;
    }

    private String baseUrl() {
        String base = properties.baseUrl();
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    // ---------- REQ-1: create ----------

    @Test
    void createReturns201WithAllFields() throws Exception {
        String body = postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/a\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(Matchers.matchesPattern("^[A-Za-z0-9]{7}$")))
                .andExpect(jsonPath("$.targetUrl").value("https://example.com/a"))
                .andExpect(jsonPath("$.expiresAt").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.totalClicks").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        String code = JsonPath.read(body, "$.code");
        assertThat(body).contains("\"expiresAt\":null");
        assertThat((String) JsonPath.read(body, "$.shortUrl")).isEqualTo(baseUrl() + "/" + code);
    }

    @Test
    void createPersistsLinkOwnedByCallingKey() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/persist\"}");

        var row = jdbc.queryForMap(
                "SELECT target_url, owner_key_id, custom_alias, deleted_at FROM links WHERE code = ?", code);
        assertThat(row.get("target_url")).isEqualTo("https://example.com/persist");
        assertThat(((Number) row.get("owner_key_id")).longValue()).isEqualTo(owner.key().id());
        assertThat(row.get("custom_alias")).isEqualTo(false);
        assertThat(row.get("deleted_at")).isNull();
    }

    @Test
    void invalidTargetUrlReturns400AndPersistsNothing() throws Exception {
        String tooLong = "https://example.com/" + "a".repeat(2048);
        long before = countLinks();
        for (String target : new String[] {"ftp://x", "not a url", tooLong, ""}) {
            postLink(owner.plaintext(), "{\"targetUrl\":" + quote(target) + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.message").isNotEmpty());
        }
        postLink(owner.plaintext(), "{}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertThat(countLinks()).isEqualTo(before);
    }

    @Test
    void missingOrUnknownKeyReturns401AndPersistsNothing() throws Exception {
        long before = countLinks();
        postLink(null, "{\"targetUrl\":\"https://example.com/a\"}")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        postLink("unknown-key-" + UUID.randomUUID(), "{\"targetUrl\":\"https://example.com/a\"}")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        assertThat(countLinks()).isEqualTo(before);
    }

    @Test
    void twoCreatesWithSameTargetGetDifferentCodes() throws Exception {
        String json = "{\"targetUrl\":\"https://example.com/same\"}";
        String first = createLink(owner.plaintext(), json);
        String second = createLink(owner.plaintext(), json);
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void generatedCodeCollisionIsRetriedAndStillReturns201() throws Exception {
        String taken = "Tk" + UUID.randomUUID().toString().replace("-", "").substring(0, 5);
        createLink(other.plaintext(), "{\"targetUrl\":\"https://example.com/first\",\"alias\":" + quote(taken) + "}");
        doReturn(taken).doCallRealMethod().when(codeGenerator).generate();

        String body = postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/second\"}")
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        String code = JsonPath.read(body, "$.code");
        assertThat(code).isNotEqualTo(taken).matches("^[A-Za-z0-9]{7}$");
        assertThat(jdbc.queryForObject("SELECT target_url FROM links WHERE code = ?", String.class, taken))
                .isEqualTo("https://example.com/first");
        assertThat(jdbc.queryForObject("SELECT target_url FROM links WHERE code = ?", String.class, code))
                .isEqualTo("https://example.com/second");
    }

    // ---------- REQ-2: alias ----------

    @Test
    void aliasReturns201WithAliasAsCode() throws Exception {
        String alias = uniqueAlias();
        postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com\",\"alias\":" + quote(alias) + "}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(alias))
                .andExpect(jsonPath("$.shortUrl").value(baseUrl() + "/" + alias));
        assertThat(jdbc.queryForObject("SELECT custom_alias FROM links WHERE code = ?", Boolean.class, alias))
                .isTrue();
    }

    @Test
    void myPromoAliasExampleReturns201() throws Exception {
        // The spec's literal example; only the first run against a fresh database can take it.
        Long existing = jdbc.queryForObject("SELECT count(*) FROM links WHERE code = 'my-promo'", Long.class);
        var result = postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com\",\"alias\":\"my-promo\"}");
        if (existing != null && existing == 0) {
            result.andExpect(status().isCreated()).andExpect(jsonPath("$.code").value("my-promo"));
        } else {
            result.andExpect(status().isConflict());
        }
    }

    @Test
    void malformedAliasReturns400() throws Exception {
        long before = countLinks();
        for (String alias : new String[] {"ab", "a".repeat(33), "has space", "bad/slash", "emoji😀x", "dot.ted"}) {
            postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com\",\"alias\":" + quote(alias) + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }
        assertThat(countLinks()).isEqualTo(before);
    }

    @Test
    void reservedAliasReturns400() throws Exception {
        long before = countLinks();
        for (String alias : new String[] {"api", "healthz", "readyz", "actuator", "swagger-ui"}) {
            postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com\",\"alias\":" + quote(alias) + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("ALIAS_RESERVED"));
        }
        assertThat(countLinks()).isEqualTo(before);
    }

    @Test
    void appAliasReturns400AliasReserved() throws Exception {
        long before = countLinks();
        for (String alias : new String[] {"app", "APP", "App"}) {
            postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com\",\"alias\":" + quote(alias) + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("ALIAS_RESERVED"))
                    .andExpect(jsonPath("$.error.message").isNotEmpty());
        }
        assertThat(countLinks()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM links WHERE lower(code) = 'app'", Long.class))
                .isZero();
    }

    @Test
    void takenAliasReturns409AndExistingLinkIsUnchanged() throws Exception {
        String alias = uniqueAlias();
        createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/original\",\"alias\":" + quote(alias) + "}");

        postLink(other.plaintext(), "{\"targetUrl\":\"https://evil.example/x\",\"alias\":" + quote(alias) + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALIAS_TAKEN"));
        postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/again\",\"alias\":" + quote(alias) + "}")
                .andExpect(status().isConflict());

        var row = jdbc.queryForMap("SELECT target_url, owner_key_id FROM links WHERE code = ?", alias);
        assertThat(row.get("target_url")).isEqualTo("https://example.com/original");
        assertThat(((Number) row.get("owner_key_id")).longValue()).isEqualTo(owner.key().id());
    }

    @Test
    void expiredLinksAliasReturns409() throws Exception {
        String alias = uniqueAlias();
        jdbc.update("INSERT INTO links (code, target_url, owner_key_id, custom_alias, expires_at) "
                        + "VALUES (?, ?, ?, true, now() - interval '1 day')",
                alias, "https://example.com/expired", owner.key().id());

        postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/new\",\"alias\":" + quote(alias) + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALIAS_TAKEN"));
        assertThat(jdbc.queryForObject("SELECT target_url FROM links WHERE code = ?", String.class, alias))
                .isEqualTo("https://example.com/expired");
    }

    @Test
    void deletedLinksAliasReturns409() throws Exception {
        String alias = uniqueAlias();
        createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/gone\",\"alias\":" + quote(alias) + "}");
        mockMvc.perform(withKey(delete(LINKS + "/" + alias), owner.plaintext())).andExpect(status().isNoContent());

        postLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/new\",\"alias\":" + quote(alias) + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALIAS_TAKEN"));
        postLink(other.plaintext(), "{\"targetUrl\":\"https://example.com/new\",\"alias\":" + quote(alias) + "}")
                .andExpect(status().isConflict());
        var row = jdbc.queryForMap("SELECT target_url, deleted_at FROM links WHERE code = ?", alias);
        assertThat(row.get("target_url")).isEqualTo("https://example.com/gone");
        assertThat(row.get("deleted_at")).isNotNull();
    }

    // ---------- REQ-3: expiry ----------

    @Test
    void futureExpiresAtIsEchoed() throws Exception {
        Instant expiresAt = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String body = postLink(owner.plaintext(),
                        "{\"targetUrl\":\"https://example.com\",\"expiresAt\":" + quote(expiresAt.toString()) + "}")
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(Instant.parse(JsonPath.read(body, "$.expiresAt"))).isEqualTo(expiresAt);
        String code = JsonPath.read(body, "$.code");

        mockMvc.perform(withKey(get(LINKS + "/" + code), owner.plaintext()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiresAt").value(Matchers.notNullValue()));
    }

    @Test
    void futureExpiresAtWithOffsetDenotesSameInstant() throws Exception {
        String withOffset = "2099-06-01T12:00:00+02:00";
        String body = postLink(owner.plaintext(),
                        "{\"targetUrl\":\"https://example.com\",\"expiresAt\":" + quote(withOffset) + "}")
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(Instant.parse(JsonPath.read(body, "$.expiresAt")))
                .isEqualTo(Instant.parse("2099-06-01T10:00:00Z"));
    }

    @Test
    void pastOrMalformedExpiresAtReturns400() throws Exception {
        long before = countLinks();
        String past = Instant.now().minus(1, ChronoUnit.HOURS).toString();
        for (String value : new String[] {past, "tomorrow", "2030-13-45T00:00:00Z", "01/01/2030"}) {
            postLink(owner.plaintext(),
                            "{\"targetUrl\":\"https://example.com\",\"expiresAt\":" + quote(value) + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }
        assertThat(countLinks()).isEqualTo(before);
    }

    // ---------- REQ-4: get ----------

    @Test
    void getByOwnerReturns200WithTotalClicks() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/get\"}");
        Long linkId = jdbc.queryForObject("SELECT id FROM links WHERE code = ?", Long.class, code);
        jdbc.update("INSERT INTO click_daily_stats (link_id, day, dimension, value, count) VALUES "
                        + "(?, DATE '2025-01-01', 'total', 'total', 3), (?, DATE '2025-01-02', 'total', 'total', 4), "
                        + "(?, DATE '2025-01-02', 'device', 'mobile', 4)",
                linkId, linkId, linkId);

        mockMvc.perform(withKey(get(LINKS + "/" + code), owner.plaintext()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.shortUrl").value(baseUrl() + "/" + code))
                .andExpect(jsonPath("$.targetUrl").value("https://example.com/get"))
                .andExpect(jsonPath("$.expiresAt").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.totalClicks").value(7));
    }

    @Test
    void getOfNewLinkHasZeroClicks() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/zero\"}");
        mockMvc.perform(withKey(get(LINKS + "/" + code), owner.plaintext()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0));
    }

    @Test
    void getWithForeignKeyReturns404() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/mine\"}");
        mockMvc.perform(withKey(get(LINKS + "/" + code), other.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));
    }

    @Test
    void getUnknownReturns404() throws Exception {
        mockMvc.perform(withKey(get(LINKS + "/" + uniqueAlias()), owner.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));
    }

    @Test
    void getWithoutValidKeyReturns401() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/auth\"}");
        mockMvc.perform(get(LINKS + "/" + code))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(withKey(get(LINKS + "/" + code), "invalid-" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    // ---------- REQ-5: delete ----------

    @Test
    void deleteByOwnerReturns204ThenGetReturns404() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/del\"}");

        mockMvc.perform(withKey(delete(LINKS + "/" + code), owner.plaintext())).andExpect(status().isNoContent());

        mockMvc.perform(withKey(get(LINKS + "/" + code), owner.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));
        mockMvc.perform(withKey(delete(LINKS + "/" + code), owner.plaintext())).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM links WHERE code = ?", Boolean.class,
                code)).isTrue();
    }

    @Test
    void deleteWithForeignKeyReturns404AndLinkStaysActive() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/keep\"}");

        mockMvc.perform(withKey(delete(LINKS + "/" + code), other.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));

        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM links WHERE code = ?", Boolean.class, code))
                .isTrue();
        mockMvc.perform(withKey(get(LINKS + "/" + code), owner.plaintext())).andExpect(status().isOk());
    }

    @Test
    void deleteUnknownReturns404() throws Exception {
        mockMvc.perform(withKey(delete(LINKS + "/" + uniqueAlias()), owner.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));
    }

    @Test
    void deleteWithoutValidKeyReturns401() throws Exception {
        String code = createLink(owner.plaintext(), "{\"targetUrl\":\"https://example.com/nokey\"}");
        mockMvc.perform(delete(LINKS + "/" + code))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(withKey(delete(LINKS + "/" + code), "invalid-" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM links WHERE code = ?", Boolean.class, code))
                .isTrue();
    }

    // ---------- OpenAPI ----------

    @Test
    void openApiDocumentsLinkEndpoints() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/links'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/links/{code}'].get").exists())
                .andExpect(jsonPath("$.paths['/api/v1/links/{code}'].delete").exists());
    }
}
