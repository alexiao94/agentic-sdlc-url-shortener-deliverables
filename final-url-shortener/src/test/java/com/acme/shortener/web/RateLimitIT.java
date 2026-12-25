package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * REQ-10, REQ-11, NFR-1: shared rate limits against real Redis and PostgreSQL. The outer class runs with
 * small limits set purely through configuration overrides on top of application-test.yml (no code change);
 * the nested class runs the same write scenario at the default limits.
 */
@TestPropertySource(properties = {
        "shortener.rate-limit.write-per-minute=3",
        "shortener.rate-limit.read-per-minute=4",
        "shortener.rate-limit.redirect-per-minute=5"})
class RateLimitIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ShortenerProperties properties;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry meterRegistry;

    @Test
    void limitsAreTakenFromConfigurationOverrides() {
        assertThat(properties.rateLimit().writePerMinute()).isEqualTo(3);
        assertThat(properties.rateLimit().readPerMinute()).isEqualTo(4);
        assertThat(properties.rateLimit().redirectPerMinute()).isEqualTo(5);
    }

    @Test
    void writeLimitPlusOneReturns429AndCreatesOrDeletesNothing() throws Exception {
        writeLimitScenario(mockMvc, apiKeyService, jdbc, meterRegistry, properties.rateLimit().writePerMinute());
    }

    @Test
    void readLimitPlusOneReturns429AndOtherKeyIsUnaffected() throws Exception {
        int limit = properties.rateLimit().readPerMinute();
        awaitFreshWindow(10);
        CreatedApiKey key = apiKeyService.create("rl-reader", Role.CLIENT);
        CreatedApiKey other = apiKeyService.create("rl-reader-other", Role.CLIENT);
        String code = createLink(mockMvc, key, "https://example.com/read");
        double rejectedBefore = counter(meterRegistry, "read");

        for (int i = 0; i < limit; i++) {
            mockMvc.perform(get("/api/v1/links/" + code).header(HttpHeaders.AUTHORIZATION, bearer(key)))
                    .andExpect(status().isOk());
        }
        expectRateLimited(mockMvc.perform(get("/api/v1/links/" + code)
                .header(HttpHeaders.AUTHORIZATION, bearer(key))).andReturn().getResponse());
        assertThat(counter(meterRegistry, "read")).isEqualTo(rejectedBefore + 1);

        // The other key has its own counter: it is not limited (and does not own the link).
        mockMvc.perform(get("/api/v1/links/" + code).header(HttpHeaders.AUTHORIZATION, bearer(other)))
                .andExpect(status().isNotFound());
        // Writes are a separate bucket from reads.
        createLink(mockMvc, key, "https://example.com/read-then-write");
    }

    @Test
    void redirectLimitPlusOneFromSameIpReturns429WithoutClick() throws Exception {
        int limit = properties.rateLimit().redirectPerMinute();
        String ip = "198.51.100.71";
        String otherIp = "198.51.100.72";
        awaitFreshWindow(10);
        CreatedApiKey owner = apiKeyService.create("rl-redirect-owner", Role.CLIENT);
        String code = createLink(mockMvc, owner, "https://example.com/hot");
        long linkId = jdbc.queryForObject("SELECT id FROM links WHERE code = ?", Long.class, code);
        double rejectedBefore = counter(meterRegistry, "redirect");

        for (int i = 0; i < limit; i++) {
            mockMvc.perform(redirectFrom(code, ip))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/hot"));
        }
        MockHttpServletResponse limited = mockMvc.perform(redirectFrom(code, ip)).andReturn().getResponse();
        expectRateLimited(limited);
        assertThat(limited.getHeader(HttpHeaders.LOCATION)).isNull();
        assertThat(counter(meterRegistry, "redirect")).isEqualTo(rejectedBefore + 1);

        // Another client IP is unaffected.
        mockMvc.perform(redirectFrom(code, otherIp))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/hot"));

        // Exactly limit + 1 clicks reach the store: the 429 produced none.
        awaitTrue(Duration.ofSeconds(60), () -> clicks(linkId) >= limit + 1);
        Thread.sleep(2_000);
        assertThat(clicks(linkId)).isEqualTo(limit + 1);

        // The Redis counters hold only an HMAC of the IP, never the IP itself.
        Set<String> keys = redis.keys("rl:redirect:*");
        assertThat(keys).isNotEmpty();
        assertThat(keys).allSatisfy(k -> assertThat(k).doesNotContain(ip).doesNotContain(otherIp)
                .doesNotContain("198.51.100"));
    }

    @Test
    void healthProbesAreNeverLimitedAndNeedNoAuth() throws Exception {
        int requests = 3 * Math.max(properties.rateLimit().redirectPerMinute(), properties.rateLimit().readPerMinute());
        for (int i = 0; i < requests; i++) {
            mockMvc.perform(get("/healthz").with(r -> {
                r.setRemoteAddr("198.51.100.80");
                return r;
            })).andExpect(status().isOk());
            mockMvc.perform(get("/readyz").with(r -> {
                r.setRemoteAddr("198.51.100.80");
                return r;
            })).andExpect(status().isOk());
        }
        assertThat(redis.keys("rl:*healthz*")).isEmpty();
        assertThat(redis.keys("rl:*readyz*")).isEmpty();
    }

    /** The same write scenario at the default limits (no overrides): 60 writes per minute per key. */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    class AtDefaultLimits extends AbstractIntegrationTest {

        @Autowired
        ApiKeyService defaultApiKeyService;

        @Autowired
        JdbcTemplate defaultJdbc;

        @Autowired
        ShortenerProperties defaultProperties;

        @Autowired
        MeterRegistry defaultMeterRegistry;

        @Test
        void writeLimitPlusOneReturns429AtDefaultLimit() throws Exception {
            assertThat(defaultProperties.rateLimit().writePerMinute()).isEqualTo(60);
            writeLimitScenario(mockMvc, defaultApiKeyService, defaultJdbc, defaultMeterRegistry,
                    defaultProperties.rateLimit().writePerMinute());
        }
    }

    // ---------------------------------------------------------------------------------------------------

    static void writeLimitScenario(MockMvc mockMvc, ApiKeyService apiKeyService, JdbcTemplate jdbc,
            MeterRegistry meterRegistry, int limit) throws Exception {
        awaitFreshWindow(20);
        CreatedApiKey key = apiKeyService.create("rl-writer", Role.CLIENT);
        CreatedApiKey other = apiKeyService.create("rl-writer-other", Role.CLIENT);

        String first = null;
        for (int i = 0; i < limit; i++) {
            String code = createLink(mockMvc, key, "https://example.com/w" + i);
            if (first == null) {
                first = code;
            }
        }
        assertThat(linkCount(jdbc, key)).isEqualTo(limit);
        double rejectedBefore = counter(meterRegistry, "write");

        // limit + 1: rejected, and nothing is created.
        MockHttpServletResponse create = mockMvc.perform(post("/api/v1/links")
                        .header(HttpHeaders.AUTHORIZATION, bearer(key))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/over\",\"alias\":\"" + alias() + "\"}"))
                .andReturn().getResponse();
        expectRateLimited(create);
        assertThat(linkCount(jdbc, key)).isEqualTo(limit);

        // A delete in the same window is rejected too, and nothing is deleted.
        MockHttpServletResponse remove = mockMvc.perform(delete("/api/v1/links/" + first)
                .header(HttpHeaders.AUTHORIZATION, bearer(key))).andReturn().getResponse();
        expectRateLimited(remove);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM links WHERE code = ? AND deleted_at IS NULL",
                Long.class, first)).isEqualTo(1L);
        assertThat(counter(meterRegistry, "write")).isEqualTo(rejectedBefore + 2);

        // A second key is unaffected.
        createLink(mockMvc, other, "https://example.com/other");
        assertThat(linkCount(jdbc, other)).isEqualTo(1);
    }

    static void expectRateLimited(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(429);
        String retryAfter = response.getHeader(HttpHeaders.RETRY_AFTER);
        assertThat(retryAfter).isNotNull();
        assertThat(Long.parseLong(retryAfter)).isBetween(1L, 60L);
        assertThat(response.getContentAsString()).contains("\"code\":\"RATE_LIMITED\"");
    }

    static String createLink(MockMvc mockMvc, CreatedApiKey key, String target) throws Exception {
        String alias = alias();
        mockMvc.perform(post("/api/v1/links")
                        .header(HttpHeaders.AUTHORIZATION, bearer(key))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"" + target + "\",\"alias\":\"" + alias + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(alias));
        return alias;
    }

    private static MockHttpServletRequestBuilder redirectFrom(String code, String ip) {
        return get("/" + code).with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    private static String alias() {
        return "rl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private static String bearer(CreatedApiKey key) {
        return "Bearer " + key.plaintext();
    }

    private static long linkCount(JdbcTemplate jdbc, CreatedApiKey key) {
        return jdbc.queryForObject("SELECT count(*) FROM links WHERE owner_key_id = ?", Long.class, key.key().id());
    }

    private static double counter(MeterRegistry meterRegistry, String bucket) {
        var counter = meterRegistry.find("ratelimit.rejected").tag("bucket", bucket).counter();
        return counter == null ? 0 : counter.count();
    }

    private long clicks(long linkId) {
        Long value = jdbc.queryForObject("SELECT count(*) FROM click_events WHERE link_id = ?", Long.class, linkId);
        return value == null ? 0 : value;
    }

    /**
     * Fixed one-minute windows: make sure a scenario that needs {@code neededSeconds} does not straddle a
     * window boundary, which would reset the counter mid-test.
     */
    static void awaitFreshWindow(int neededSeconds) throws InterruptedException {
        long second = Instant.now().getEpochSecond() % 60;
        if (second > 60 - neededSeconds - 1) {
            Thread.sleep((60 - second + 1) * 1000);
        }
    }

    private static void awaitTrue(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within %s", timeout).isLessThan(deadline);
            Thread.sleep(200);
        }
    }
}
