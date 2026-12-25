package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.MutableClock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/** REQ-6: the per-IP hourly registration limit (default 5), with the hour pinned by a MutableClock. */
@Import(WebRegistrationRateLimitIT.ClockTestConfiguration.class)
class WebRegistrationRateLimitIT extends AbstractIntegrationTest {

    static final String VALID = "Pw-" + UUID.randomUUID();

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2031-03-01T10:00:00Z"));
        }
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MutableClock clock;

    @BeforeEach
    void pinHour() {
        clock.set(Instant.parse("2031-03-01T10:00:00Z"));
    }

    static String randomIp() {
        return "10.99." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(1, 255);
    }

    private MockHttpServletResponse submit(String ip, String email, String forwardedFor) throws Exception {
        var request = post("/app/register").with(csrf())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("email", email)
                .param("password", VALID)
                .with(r -> {
                    r.setRemoteAddr(ip);
                    return r;
                });
        if (forwardedFor != null) {
            request = request.header("X-Forwarded-For", forwardedFor);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM api_keys", Integer.class);
    }

    private static String email() {
        return "rl." + UUID.randomUUID() + "@example.com";
    }

    @Test
    void sixthSubmissionFromTheSameIpGives429WithRetryLaterPageAndNoRow() throws Exception {
        String ip = randomIp();
        // Successful and failed submissions both count: 3 valid, 2 invalid.
        for (int i = 0; i < 3; i++) {
            assertThat(submit(ip, email(), null).getStatus()).isEqualTo(302);
        }
        for (int i = 0; i < 2; i++) {
            assertThat(submit(ip, "not-an-email", null).getStatus()).isEqualTo(400);
        }
        int before = rows();

        MockHttpServletResponse sixth = submit(ip, email(), null);

        assertThat(sixth.getStatus()).isEqualTo(429);
        assertThat(sixth.getContentType()).startsWith("text/html");
        assertThat(sixth.getContentAsString()).contains("Too many requests")
                .contains("try again later");
        assertThat(Long.parseLong(sixth.getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1L, 3600L);
        assertThat(rows()).isEqualTo(before);

        // Another client IP is not affected.
        assertThat(submit(randomIp(), email(), null).getStatus()).isEqualTo(302);
    }

    @Test
    void forwardedForHeaderDoesNotChangeTheCountedRemoteAddress() throws Exception {
        String ip = randomIp();
        for (int i = 0; i < 5; i++) {
            assertThat(submit(ip, email(), "203.0.113." + i).getStatus()).isEqualTo(302);
        }
        int before = rows();

        // A spoofed header cannot buy a fresh bucket; the remote address is what counts.
        assertThat(submit(ip, email(), "198.51.100.77").getStatus()).isEqualTo(429);
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void theLimitResetsInTheNextHour() throws Exception {
        String ip = randomIp();
        for (int i = 0; i < 5; i++) {
            submit(ip, email(), null);
        }
        assertThat(submit(ip, email(), null).getStatus()).isEqualTo(429);

        clock.advance(java.time.Duration.ofHours(1));

        assertThat(submit(ip, email(), null).getStatus()).isEqualTo(302);
    }
}

/** REQ-6: the limit is configurable; with 6 per hour the 6th submission succeeds and the 7th is refused. */
@org.springframework.test.context.TestPropertySource(properties = "shortener.registration.rate-limit-per-hour=6")
@Import(WebRegistrationRateLimitIT.ClockTestConfiguration.class)
class WebRegistrationRaisedLimitIT extends AbstractIntegrationTest {

    @Autowired
    MutableClock clock;

    @BeforeEach
    void pinHour() {
        clock.set(Instant.parse("2031-03-01T10:00:00Z"));
    }

    private MockHttpServletResponse submit(String ip) throws Exception {
        return mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", "raised." + UUID.randomUUID() + "@example.com")
                        .param("password", WebRegistrationRateLimitIT.VALID)
                        .with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        }))
                .andReturn().getResponse();
    }

    @Test
    void sixthSucceedsWithARaisedLimit() throws Exception {
        String ip = WebRegistrationRateLimitIT.randomIp();
        for (int i = 0; i < 6; i++) {
            assertThat(submit(ip).getStatus()).isEqualTo(302);
        }
        assertThat(submit(ip).getStatus()).isEqualTo(429);
    }
}
