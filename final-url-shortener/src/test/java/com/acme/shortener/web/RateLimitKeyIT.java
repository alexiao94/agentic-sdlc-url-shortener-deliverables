package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.MutableClock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;

/**
 * REQ-2: the Redis rate-limit keys are {@code rl:{bucket}:{hash}:{window}} with literal, captured hashes, and a
 * counter seeded by an older build is incremented, not reset.
 */
@Import(RateLimitKeyIT.ClockTestConfiguration.class)
class RateLimitKeyIT extends AbstractIntegrationTest {

    static final String IP = "198.51.100.201";
    /** HMAC-SHA256 of IP keyed as the pre-refactor build did, for the test profile's analytics value. */
    static final String IP_HASH = "d2beba3f1728b9509903a4685417fa8d950009a365999af0eb72e950c94cc9b7";

    static final Instant NOW = Instant.parse("2031-03-01T10:00:00Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(NOW);
        }
    }

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MutableClock clock;

    @BeforeEach
    void pinTime() {
        clock.set(NOW);
    }

    @Test
    void redirectCounterKeyIsLiteralAndASeededCounterIsIncremented() throws Exception {
        String key = "rl:redirect:" + IP_HASH + ":" + (NOW.getEpochSecond() / 60);
        redis.opsForValue().set(key, "7", Duration.ofSeconds(120));

        mockMvc.perform(get("/rl-key-it").with(r -> {
            r.setRemoteAddr(IP);
            return r;
        })).andReturn();

        assertThat(redis.opsForValue().get(key)).isEqualTo("8");
    }

    @Test
    void registrationCounterKeyIsLiteralAndASeededCounterIsIncremented() throws Exception {
        String key = "rl:register:" + IP_HASH + ":" + (NOW.getEpochSecond() / 3600);
        redis.opsForValue().set(key, "2", Duration.ofSeconds(3600));

        mockMvc.perform(post("/app/register").with(csrf())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("email", "not-an-email")
                .param("password", "x")
                .with(r -> {
                    r.setRemoteAddr(IP);
                    return r;
                })).andReturn();

        assertThat(redis.opsForValue().get(key)).isEqualTo("3");
    }

    @Test
    void loginCounterKeyIsLiteralAndASeededCounterIsIncremented() throws Exception {
        long window = NOW.getEpochSecond() / Duration.ofMinutes(15).toSeconds();
        String key = "rl:login-ip:" + IP_HASH + ":" + window;
        redis.opsForValue().set(key, "4", Duration.ofSeconds(900));

        mockMvc.perform(post("/app/login").with(csrf())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("email", "nobody@example.com")
                .param("password", "wrong-password-value")
                .with(r -> {
                    r.setRemoteAddr(IP);
                    return r;
                })).andReturn();

        assertThat(redis.opsForValue().get(key)).isEqualTo("5");
    }
}
