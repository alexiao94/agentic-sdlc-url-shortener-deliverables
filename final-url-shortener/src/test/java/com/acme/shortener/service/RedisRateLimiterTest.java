package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.acme.shortener.service.RedisRateLimiter.Decision;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** REQ-10, NFR-1, REQ-6: one script call per decision, window key format, and fail-open on Redis errors. */
class RedisRateLimiterTest {

    private static final Instant NOW = Instant.parse("2025-03-01T12:34:56Z");
    private static final long MINUTE = NOW.getEpochSecond() / 60;
    private static final long HOUR = NOW.getEpochSecond() / 3600;
    private static final long QUARTER = NOW.getEpochSecond() / 900;

    private StringRedisTemplate redis;
    private SimpleMeterRegistry meterRegistry;
    private RedisRateLimiter limiter;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        meterRegistry = new SimpleMeterRegistry();
        limiter = new RedisRateLimiter(redis, meterRegistry, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private double failOpen() {
        var counter = meterRegistry.find("ratelimit.failopen").counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void allowsUpToTheLimitAndUsesTheMinuteWindowKey() {
        doReturn(List.of(3L, 42L)).when(redis).execute(any(RedisScript.class), anyList(), anyString());

        Decision decision = limiter.check("write", "17", 3);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.count()).isEqualTo(3);
        verify(redis).execute(any(RedisScript.class), eq(List.of("rl:write:17:" + MINUTE)), eq("60"));
        assertThat(failOpen()).isZero();
    }

    @Test
    void windowOverloadBuildsTheHourlyKeyFromThePinnedClock() {
        doReturn(List.of(1L, 3000L)).when(redis).execute(any(RedisScript.class), anyList(), anyString());

        Decision decision = limiter.check("register", "abc", 5, 3600);

        assertThat(decision.allowed()).isTrue();
        verify(redis).execute(any(RedisScript.class), eq(List.of("rl:register:abc:" + HOUR)), eq("3600"));
    }

    @Test
    void sixtySecondDelegationProducesTheSameKeysForExistingBuckets() {
        doReturn(List.of(1L, 42L)).when(redis).execute(any(RedisScript.class), anyList(), anyString());

        limiter.check("read", "9", 10);
        limiter.check("read", "9", 10, 60);

        verify(redis, org.mockito.Mockito.times(2))
                .execute(any(RedisScript.class), eq(List.of("rl:read:9:" + MINUTE)), eq("60"));
    }

    @Test
    void rejectionsAreCountedPerBucket() {
        doReturn(List.of(6L, 100L)).when(redis).execute(any(RedisScript.class), anyList(), anyString());

        Decision decision = limiter.check("register", "abc", 5, 3600);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterSeconds()).isEqualTo(100);
        assertThat(meterRegistry.find("ratelimit.rejected").tag("bucket", "register").counter().count())
                .isEqualTo(1);
    }

    @Test
    void rejectsAboveTheLimitWithTtlAsRetryAfter() {
        doReturn(List.of(4L, 42L)).when(redis).execute(any(RedisScript.class), anyList(), anyString());

        Decision decision = limiter.check("write", "17", 3);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterSeconds()).isEqualTo(42);
    }

    @Test
    void differentIdsUseDifferentKeys() {
        assertThat(RedisRateLimiter.key("read", "1", MINUTE)).isNotEqualTo(RedisRateLimiter.key("read", "2", MINUTE));
        assertThat(RedisRateLimiter.key("read", "1", MINUTE)).isNotEqualTo(RedisRateLimiter.key("write", "1", MINUTE));
        assertThat(RedisRateLimiter.key("read", "1", MINUTE)).isEqualTo("rl:read:1:" + MINUTE);
    }

    @Test
    void failsOpenWhenRedisTemplateThrows() {
        doThrow(new RedisConnectionFailureException("down"))
                .when(redis).execute(any(RedisScript.class), anyList(), anyString());

        Decision decision = limiter.check("redirect", "abc", 1);

        assertThat(decision.allowed()).isTrue();
        assertThat(failOpen()).isEqualTo(1);
    }

    @Test
    void windowOverloadFailsOpenAndIsCounted() {
        doThrow(new RedisConnectionFailureException("down"))
                .when(redis).execute(any(RedisScript.class), anyList(), anyString());

        Decision decision = limiter.check("register", "abc", 5, 3600);

        assertThat(decision.allowed()).isTrue();
        assertThat(failOpen()).isEqualTo(1);
    }

    @Test
    void failsOpenOnScriptErrorsAndUnexpectedResults() {
        doThrow(new RedisSystemException("script error", new RuntimeException()))
                .when(redis).execute(any(RedisScript.class), anyList(), anyString());
        assertThat(limiter.check("read", "1", 1).allowed()).isTrue();

        doReturn(null).when(redis).execute(any(RedisScript.class), anyList(), anyString());
        assertThat(limiter.check("read", "1", 1).allowed()).isTrue();

        assertThat(failOpen()).isEqualTo(2);
    }

    @Test
    void refundRunsTheScriptOnTheWindowKey() {
        doReturn(0L).when(redis).execute(any(RedisScript.class), anyList());

        limiter.refund("login-account", "abc", 900);

        verify(redis).execute(any(RedisScript.class), eq(List.of("rl:login-account:abc:" + QUARTER)));
        assertThat(failOpen()).isZero();
    }

    @Test
    void refundFailsOpenWhenRedisThrowsAndIsCounted() {
        doThrow(new RedisConnectionFailureException("down")).when(redis).execute(any(RedisScript.class), anyList());

        limiter.refund("login-ip", "abc", 900);

        assertThat(failOpen()).isEqualTo(1);
    }
}
