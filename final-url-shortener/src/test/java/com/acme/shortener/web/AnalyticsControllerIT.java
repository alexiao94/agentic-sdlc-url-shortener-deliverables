package com.acme.shortener.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** REQ-8: analytics query API over seeded click_daily_stats rows, with security filters. */
class AnalyticsControllerIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    private CreatedApiKey owner;
    private CreatedApiKey other;
    private String code;
    private long linkId;

    @BeforeEach
    void createLink() throws Exception {
        owner = apiKeyService.create("analytics-owner", Role.CLIENT);
        other = apiKeyService.create("analytics-other", Role.CLIENT);
        String body = mockMvc.perform(withKey(post("/api/v1/links"), owner.plaintext())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/analytics\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        code = JsonPath.read(body, "$.code");
        Long id = jdbc.queryForObject("SELECT id FROM links WHERE code = ?", Long.class, code);
        linkId = id;
    }

    private static MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder request, String key) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + key);
    }

    private String analyticsUrl() {
        return "/api/v1/links/" + code + "/analytics";
    }

    private void seed(LocalDate day, String dimension, String value, long count) {
        jdbc.update("INSERT INTO click_daily_stats (link_id, day, dimension, value, count) VALUES (?, ?, ?, ?, ?)",
                linkId, day, dimension, value, count);
    }

    @Test
    void ownerGets200WithTotalsDailyAndSortedBreakdowns() throws Exception {
        LocalDate d1 = LocalDate.of(2025, 1, 10);
        LocalDate d2 = LocalDate.of(2025, 1, 11);
        seed(d1, "total", "total", 3);
        seed(d2, "total", "total", 5);
        seed(d1, "device", "desktop", 3);
        seed(d2, "device", "mobile", 5);
        seed(d1, "browser", "firefox", 1);
        seed(d1, "browser", "chrome", 2);
        seed(d2, "browser", "chrome", 5);
        seed(d1, "referrer", "unknown", 3);
        seed(d2, "referrer", "news.site.com", 5);
        seed(d1, "country", "DE", 3);
        seed(d2, "country", "US", 5);
        // Outside the requested range: must not be counted.
        seed(LocalDate.of(2025, 1, 13), "total", "total", 100);
        seed(LocalDate.of(2025, 1, 13), "device", "mobile", 100);

        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext())
                        .param("from", "2025-01-10").param("to", "2025-01-12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(8))
                .andExpect(jsonPath("$.daily.length()").value(3))
                .andExpect(jsonPath("$.daily[0].date").value("2025-01-10"))
                .andExpect(jsonPath("$.daily[0].count").value(3))
                .andExpect(jsonPath("$.daily[1].date").value("2025-01-11"))
                .andExpect(jsonPath("$.daily[1].count").value(5))
                .andExpect(jsonPath("$.daily[2].date").value("2025-01-12"))
                .andExpect(jsonPath("$.daily[2].count").value(0))
                .andExpect(jsonPath("$.referrers.length()").value(2))
                .andExpect(jsonPath("$.referrers[0].domain").value("news.site.com"))
                .andExpect(jsonPath("$.referrers[0].count").value(5))
                .andExpect(jsonPath("$.referrers[1].domain").value("unknown"))
                .andExpect(jsonPath("$.referrers[1].count").value(3))
                .andExpect(jsonPath("$.devices.length()").value(2))
                .andExpect(jsonPath("$.devices[0].class").value("mobile"))
                .andExpect(jsonPath("$.devices[0].count").value(5))
                .andExpect(jsonPath("$.devices[1].class").value("desktop"))
                .andExpect(jsonPath("$.devices[1].count").value(3))
                .andExpect(jsonPath("$.browsers.length()").value(2))
                .andExpect(jsonPath("$.browsers[0].class").value("chrome"))
                .andExpect(jsonPath("$.browsers[0].count").value(7))
                .andExpect(jsonPath("$.browsers[1].class").value("firefox"))
                .andExpect(jsonPath("$.browsers[1].count").value(1))
                .andExpect(jsonPath("$.countries.length()").value(2))
                .andExpect(jsonPath("$.countries[0].country").value("US"))
                .andExpect(jsonPath("$.countries[0].count").value(5))
                .andExpect(jsonPath("$.countries[1].country").value("DE"))
                .andExpect(jsonPath("$.countries[1].count").value(3));
    }

    @Test
    void omittedRangeCoversLast30UtcDays() throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        seed(today, "total", "total", 4);
        seed(today.minusDays(29), "total", "total", 2);
        seed(today.minusDays(30), "total", "total", 50);

        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(6))
                .andExpect(jsonPath("$.daily.length()").value(30))
                .andExpect(jsonPath("$.daily[0].date").value(today.minusDays(29).toString()))
                .andExpect(jsonPath("$.daily[29].date").value(today.toString()))
                .andExpect(jsonPath("$.daily[29].count").value(4))
                .andExpect(jsonPath("$.devices.length()").value(0));
    }

    @Test
    void foreignKeyReturns404() throws Exception {
        seed(LocalDate.of(2025, 1, 10), "total", "total", 3);
        mockMvc.perform(withKey(get(analyticsUrl()), other.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));
    }

    @Test
    void unknownLinkReturns404() throws Exception {
        mockMvc.perform(withKey(get("/api/v1/links/no-" + UUID.randomUUID().toString().substring(0, 8)
                        + "/analytics"), owner.plaintext()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("LINK_NOT_FOUND"));
    }

    @Test
    void missingOrInvalidKeyReturns401() throws Exception {
        mockMvc.perform(get(analyticsUrl()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(withKey(get(analyticsUrl()), "invalid-" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void fromAfterToReturns400() throws Exception {
        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext())
                        .param("from", "2025-02-01").param("to", "2025-01-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void rangeOver365DaysReturns400() throws Exception {
        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext())
                        .param("from", "2024-01-01").param("to", "2024-12-31"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext())
                        .param("from", "2024-01-01").param("to", "2024-12-30"))
                .andExpect(status().isOk());
    }

    @Test
    void badDateReturns400() throws Exception {
        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext()).param("from", "2025-13-45"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mockMvc.perform(withKey(get(analyticsUrl()), owner.plaintext()).param("to", "yesterday"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void openApiDocumentsAnalyticsEndpoint() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/links/{code}/analytics'].get").exists());
    }
}
