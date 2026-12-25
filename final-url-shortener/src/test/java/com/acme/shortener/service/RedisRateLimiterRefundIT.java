package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.shortener.TestcontainersConfiguration;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

/** REQ-6, REQ-8: refund against real Redis: DECR only above 0, no key means no-op. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class RedisRateLimiterRefundIT {

    private static final long WINDOW = 900;

    @Autowired
    RedisRateLimiter limiter;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    Clock clock;

    private String redisKey(String id) {
        return RedisRateLimiter.key("refund-test", id, clock.instant().getEpochSecond() / WINDOW);
    }

    @Test
    void refundDecrementsAReservation() {
        String id = UUID.randomUUID().toString();
        limiter.check("refund-test", id, 5, WINDOW);
        limiter.check("refund-test", id, 5, WINDOW);

        limiter.refund("refund-test", id, WINDOW);

        assertThat(redis.opsForValue().get(redisKey(id))).isEqualTo("1");
    }

    @Test
    void refundNeverGoesBelowZero() {
        String id = UUID.randomUUID().toString();
        limiter.check("refund-test", id, 5, WINDOW);

        limiter.refund("refund-test", id, WINDOW);
        limiter.refund("refund-test", id, WINDOW);
        limiter.refund("refund-test", id, WINDOW);

        assertThat(redis.opsForValue().get(redisKey(id))).isEqualTo("0");
    }

    @Test
    void refundWithoutKeyIsANoOp() {
        String id = UUID.randomUUID().toString();

        limiter.refund("refund-test", id, WINDOW);

        assertThat(redis.hasKey(redisKey(id))).isFalse();
    }
}
