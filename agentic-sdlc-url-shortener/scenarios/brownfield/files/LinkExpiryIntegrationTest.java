package com.acme.shortener;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** FEAT-77 link expiry and the BUG-142 regression, with a controllable clock. */
@SpringBootTest
@ActiveProfiles("test")
class LinkExpiryIntegrationTest {

    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-06-01T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    WebApplicationContext context;
    @Autowired
    MutableClock clock;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    ResultActions create(String json) throws Exception {
        return mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    String code(ResultActions created) throws Exception {
        return JsonPath.read(created.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.code");
    }

    @Test
    void disabledLinkStopsRedirectingImmediately() throws Exception {
        String code = code(create("{\"url\":\"https://example.com/bug142\"}"));
        mvc.perform(get("/" + code)).andExpect(status().isFound()); // warms the redirect cache
        mvc.perform(delete("/api/v1/links/" + code)).andExpect(status().isNoContent());
        mvc.perform(get("/" + code)).andExpect(status().isNotFound());
    }

    @Test
    void linkStopsRedirectingAfterExpiry() throws Exception {
        Instant expiry = clock.instant().plus(Duration.ofHours(1));
        String code = code(create("{\"url\":\"https://example.com/sale\",\"expiresAt\":\"" + expiry + "\"}"));
        mvc.perform(get("/" + code)).andExpect(status().isFound());
        clock.advance(Duration.ofHours(2));
        mvc.perform(get("/" + code)).andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("link_expired"));
        mvc.perform(get("/api/v1/links/" + code)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"));
    }

    @Test
    void linkStopsRedirectingAfterMaxClicks() throws Exception {
        String code = code(create("{\"url\":\"https://example.com/once\",\"maxClicks\":2}"));
        mvc.perform(get("/" + code)).andExpect(status().isFound());
        mvc.perform(get("/" + code)).andExpect(status().isFound());
        mvc.perform(get("/" + code)).andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("link_expired"));
        mvc.perform(get("/api/v1/links/" + code)).andExpect(jsonPath("$.clicksRemaining").value(0))
                .andExpect(jsonPath("$.status").value("EXPIRED"));
    }

    @Test
    void expiresAtMustBeInTheFutureAndMaxClicksPositive() throws Exception {
        create("{\"url\":\"https://example.com\",\"expiresAt\":\"" + clock.instant().minusSeconds(1) + "\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("invalid_expiry"));
        create("{\"url\":\"https://example.com\",\"maxClicks\":0}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("validation_error"));
    }

    @Test
    void linkResponseReportsLifecycleStatus() throws Exception {
        Instant expiry = clock.instant().plus(Duration.ofDays(7));
        create("{\"url\":\"https://example.com\",\"customAlias\":\"week-sale\",\"expiresAt\":\"" + expiry
                + "\",\"maxClicks\":100}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.expiresAt").value(expiry.toString()))
                .andExpect(jsonPath("$.maxClicks").value(100))
                .andExpect(jsonPath("$.clicksRemaining").value(100));
    }
}
