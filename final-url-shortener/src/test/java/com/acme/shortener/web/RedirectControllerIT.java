package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** REQ-6, REQ-3, REQ-5, NFR-2: public redirect through the Redis cache with PostgreSQL fallback. */
class RedirectControllerIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry meterRegistry;

    @MockitoSpyBean
    StringRedisTemplate redis;

    private CreatedApiKey owner;
    private CreatedApiKey other;

    @BeforeEach
    void createKeys() {
        owner = apiKeyService.create("redirect-owner", Role.CLIENT);
        other = apiKeyService.create("redirect-other", Role.CLIENT);
    }

    private static String uniqueAlias() {
        return "r-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private String createLink(String target, Instant expiresAt) throws Exception {
        String alias = uniqueAlias();
        String json = "{\"targetUrl\":\"" + target + "\",\"alias\":\"" + alias + "\""
                + (expiresAt == null ? "" : ",\"expiresAt\":\"" + expiresAt + "\"") + "}";
        mockMvc.perform(post("/api/v1/links").header(HttpHeaders.AUTHORIZATION, "Bearer " + owner.plaintext())
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated());
        return alias;
    }

    private void insertLink(String code, String target, String expiresAtSql) {
        jdbc.update("INSERT INTO links (code, target_url, owner_key_id, custom_alias, expires_at) "
                + "VALUES (?, ?, ?, true, " + expiresAtSql + ")", code, target, owner.key().id());
    }

    private double counter(String name) {
        var counter = meterRegistry.find(name).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void unauthenticatedGetRedirectsWith302AndNoStore() throws Exception {
        String code = createLink("https://example.com/landing?x=1", null);

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing?x=1"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store")));
        // Second request is served from the warm cache with the same outcome.
        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing?x=1"));
        assertThat(redis.hasKey("r:" + code)).isTrue();
        assertThat(redis.opsForHash().keys("r:" + code)).containsExactlyInAnyOrder("targetUrl", "expiresAt");
        assertThat(redis.getExpire("r:" + code)).isPositive();
    }

    @Test
    void existingCodeStillRedirectsToItsTargetNextToTheHomepageRoutes() throws Exception {
        String code = createLink("https://example.com/still-works", null);

        mockMvc.perform(get("/app")).andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/app/"));
        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/still-works"));
    }

    @Test
    void unknownCodeReturns404() throws Exception {
        mockMvc.perform(get("/" + uniqueAlias()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    @Test
    void headReturnsSameStatusAndLocationAsGet() throws Exception {
        String code = createLink("https://example.com/head", null);

        MockHttpServletResponse getResponse = mockMvc.perform(get("/" + code)).andReturn().getResponse();
        MockHttpServletResponse headResponse = mockMvc.perform(head("/" + code)).andReturn().getResponse();
        assertThat(headResponse.getStatus()).isEqualTo(getResponse.getStatus()).isEqualTo(302);
        assertThat(headResponse.getHeader(HttpHeaders.LOCATION))
                .isEqualTo(getResponse.getHeader(HttpHeaders.LOCATION)).isEqualTo("https://example.com/head");

        String unknown = uniqueAlias();
        assertThat(mockMvc.perform(head("/" + unknown)).andReturn().getResponse().getStatus())
                .isEqualTo(mockMvc.perform(get("/" + unknown)).andReturn().getResponse().getStatus())
                .isEqualTo(404);
    }

    @Test
    void expiredLinkReturns410WithoutLocationAndFutureExpiryRedirects() throws Exception {
        String expired = uniqueAlias();
        insertLink(expired, "https://example.com/old", "now() - interval '1 minute'");
        mockMvc.perform(get("/" + expired))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("LINK_EXPIRED"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));
        mockMvc.perform(head("/" + expired))
                .andExpect(status().isGone())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));

        String future = createLink("https://example.com/future", Instant.now().plus(1, ChronoUnit.DAYS));
        mockMvc.perform(get("/" + future))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/future"));
    }

    @Test
    void expiryIsCheckedAgainstCachedValueOnEveryHit() throws Exception {
        String code = createLink("https://example.com/soon", Instant.now().plus(1, ChronoUnit.HOURS));
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());
        assertThat(redis.hasKey("r:" + code)).isTrue();

        // The cached expiry has passed (as it would once time moves on); the cache hit must yield 410.
        redis.opsForHash().put("r:" + code, "expiresAt", Instant.now().minusSeconds(1).toString());

        mockMvc.perform(get("/" + code))
                .andExpect(status().isGone())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    @Test
    void deleteEvictsWarmCacheSoRedirectReturns404() throws Exception {
        String code = createLink("https://example.com/delete-me", null);
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());
        assertThat(redis.hasKey("r:" + code)).isTrue();

        mockMvc.perform(delete("/api/v1/links/" + code)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + owner.plaintext()))
                .andExpect(status().isNoContent());

        assertThat(redis.hasKey("r:" + code)).isFalse();
        mockMvc.perform(get("/" + code))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    @Test
    void foreignOwnerDeleteReturns404AndLinkStillRedirects() throws Exception {
        String code = createLink("https://example.com/keep", null);
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());

        mockMvc.perform(delete("/api/v1/links/" + code)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + other.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/keep"));
    }

    @Test
    void redisFailureFallsBackToPostgresAndCountsFailure() throws Exception {
        String code = createLink("https://example.com/fallback", null);
        double failuresBefore = counter("redirect.cache.failures");
        doThrow(new RedisConnectionFailureException("simulated outage")).when(redis).opsForHash();

        mockMvc.perform(get("/" + code))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/fallback"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store")));

        assertThat(counter("redirect.cache.failures")).isGreaterThan(failuresBefore);
    }

    @Test
    void redirectLatencyTimerIsRecorded() throws Exception {
        String code = createLink("https://example.com/timed", null);
        Timer timer = meterRegistry.find("redirect.latency").tag("outcome", "redirect").timer();
        long before = timer == null ? 0 : timer.count();

        mockMvc.perform(get("/" + code)).andExpect(status().isFound());

        Timer after = meterRegistry.find("redirect.latency").tag("outcome", "redirect").timer();
        assertThat(after).isNotNull();
        assertThat(after.count()).isEqualTo(before + 1);
    }
}
