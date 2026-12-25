package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** REQ-7, REQ-12, NFR-4, NFR-5: redirect to click_events and click_daily_stats through the Redis Stream. */
class ClickPipelineIT extends AbstractIntegrationTest {

    private static final String IP = "203.0.113.77";
    private static final String MOBILE_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1";
    private static final String REFERER = "https://news.site.com/a?b=c";
    /** NFR-4: clicks are reflected in analytics within 5 minutes. */
    private static final Duration FRESHNESS = Duration.ofMinutes(5);

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry meterRegistry;

    @Autowired
    ClickEventPublisher publisher;

    @Autowired
    ClickStreamConsumer consumer;

    @MockitoSpyBean
    StringRedisTemplate redis;

    private CreatedApiKey owner;

    @BeforeEach
    void createOwner() {
        owner = apiKeyService.create("pipeline-owner", Role.CLIENT);
    }

    private String createLink(String target) throws Exception {
        String alias = "p-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        mockMvc.perform(post("/api/v1/links").header(HttpHeaders.AUTHORIZATION, "Bearer " + owner.plaintext())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"" + target + "\",\"alias\":\"" + alias + "\"}"))
                .andExpect(status().isCreated());
        return alias;
    }

    private long linkId(String code) {
        return jdbc.queryForObject("SELECT id FROM links WHERE code = ?", Long.class, code);
    }

    private static MockHttpServletRequestBuilder mobileRedirect(String code) {
        return get("/" + code)
                .header(HttpHeaders.USER_AGENT, MOBILE_UA)
                .header(HttpHeaders.REFERER, REFERER)
                .with(request -> {
                    request.setRemoteAddr(IP);
                    return request;
                });
    }

    private double counter(String name) {
        var counter = meterRegistry.find(name).counter();
        return counter == null ? 0 : counter.count();
    }

    private static void awaitTrue(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within %s", timeout).isLessThan(deadline);
            Thread.sleep(200);
        }
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    @Test
    void redirectBecomesClickRowWithReferrerHostOnlyAndNoRawData() throws Exception {
        String code = createLink("https://example.com/privacy");
        long linkId = linkId(code);

        mockMvc.perform(mobileRedirect(code)).andExpect(status().isFound());

        awaitTrue(Duration.ofSeconds(60),
                () -> count("SELECT COUNT(*) FROM click_events WHERE link_id = ?", linkId) == 1);

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM click_events WHERE link_id = ?", linkId);
        assertThat(row.get("referrer_domain")).isEqualTo("news.site.com");
        assertThat(row.get("device_class")).isEqualTo("mobile");
        assertThat(row.get("browser_class")).isEqualTo("safari");
        assertThat(row.get("country")).isEqualTo("unknown");
        assertThat(row).containsOnlyKeys("event_id", "link_id", "occurred_at", "referrer_domain", "device_class",
                "browser_class", "country", "visitor_hash");
        for (Object value : row.values()) {
            assertThat(String.valueOf(value))
                    .doesNotContain(IP)
                    .doesNotContain(MOBILE_UA)
                    .doesNotContain("Mozilla")
                    .doesNotContain("iPhone")
                    .doesNotContain("/a")
                    .doesNotContain("b=c")
                    .doesNotContain("https://");
        }
        List<Map<String, Object>> stats = jdbc.queryForList(
                "SELECT dimension, value FROM click_daily_stats WHERE link_id = ?", linkId);
        assertThat(stats).isNotEmpty();
        for (Map<String, Object> stat : stats) {
            assertThat(String.valueOf(stat.get("value")))
                    .doesNotContain(IP).doesNotContain("Mozilla").doesNotContain("/a").doesNotContain("b=c");
        }
        assertThat(counter("clicks.written")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void fiveMobileRedirectsAppearInAnalyticsWithinFreshnessTarget() throws Exception {
        String code = createLink("https://example.com/fresh");
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        long start = System.nanoTime();

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(mobileRedirect(code)).andExpect(status().isFound());
        }

        String[] body = new String[1];
        awaitTrue(FRESHNESS, () -> {
            try {
                body[0] = mockMvc.perform(get("/api/v1/links/" + code + "/analytics")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + owner.plaintext()))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return ((Number) JsonPath.read(body[0], "$.total")).longValue() == 5;
        });
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThanOrEqualTo(FRESHNESS);

        List<Number> mobile = JsonPath.read(body[0], "$.devices[?(@.class == 'mobile')].count");
        assertThat(mobile).singleElement().extracting(Number::longValue).isEqualTo(5L);
        if (day.equals(LocalDate.now(ZoneOffset.UTC))) {
            List<Number> today = JsonPath.read(body[0], "$.daily[?(@.date == '" + day + "')].count");
            assertThat(today).singleElement().extracting(Number::longValue).isEqualTo(5L);
        }
        List<Number> referrers = JsonPath.read(body[0], "$.referrers[?(@.domain == 'news.site.com')].count");
        assertThat(referrers).singleElement().extracting(Number::longValue).isEqualTo(5L);
        assertThat(meterRegistry.find("analytics.lag.seconds").gauge()).isNotNull();
    }

    @Test
    void redirectStaysFastAndCorrectWhilePublisherRedisOperationsFail() throws Exception {
        String code = createLink("https://example.com/no-analytics");
        // Warm the redirect cache and code paths.
        mockMvc.perform(get("/" + code)).andExpect(status().isFound());
        awaitTrue(Duration.ofSeconds(30), () -> publisher.bufferSize() == 0);

        consumer.stop();
        try {
            double failedBefore = counter("clicks.failed");
            doThrow(new RedisConnectionFailureException("simulated stream outage")).when(redis).opsForStream();

            for (int i = 0; i < 10; i++) {
                long begin = System.nanoTime();
                mockMvc.perform(mobileRedirect(code))
                        .andExpect(status().isFound())
                        .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/no-analytics"));
                assertThat(Duration.ofNanos(System.nanoTime() - begin)).isLessThan(Duration.ofMillis(500));
            }

            awaitTrue(Duration.ofSeconds(10), () -> counter("clicks.failed") > failedBefore);
            assertThat(publisher.bufferSize()).isPositive();
        } finally {
            consumer.start();
        }
    }
}
