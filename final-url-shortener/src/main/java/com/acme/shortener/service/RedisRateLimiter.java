package com.acme.shortener.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Service;

/**
 * Shared fixed-window rate limiter. Each decision is a single Lua script ({@code scripts/rate_limit.lua}):
 * INCR plus EXPIRE (the window) on {@code rl:{bucket}:{id}:{window index}}, returning the count and the TTL.
 * Because the counter lives in Redis, the limit holds across all instances. Any Redis error fails open: the
 * request is allowed and {@code ratelimit_failopen_total} is incremented. Logs carry only the exception
 * type, never the identifier. {@link #refund} gives one reservation back
 * ({@code scripts/rate_limit_refund.lua}), so a counter can count failures only.
 */
@Service
public class RedisRateLimiter {

    static final String KEY_PREFIX = "rl:";
    static final long WINDOW_SECONDS = 60;

    /** Buckets whose rejections the rate limit filter already counts in {@code ratelimit.rejected}. */
    private static final Set<String> COUNTED_BY_FILTER = Set.of("write", "read", "redirect");

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SCRIPT = loadScript();

    private static final RedisScript<Long> REFUND_SCRIPT = loadRefundScript();

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final Counter failOpen;

    public RedisRateLimiter(StringRedisTemplate redis, MeterRegistry meterRegistry) {
        this(redis, meterRegistry, Clock.systemUTC());
    }

    @Autowired
    public RedisRateLimiter(StringRedisTemplate redis, MeterRegistry meterRegistry, Clock clock) {
        this.redis = redis;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.failOpen = Counter.builder("ratelimit.failopen")
                .description("Rate limit decisions allowed because Redis was unavailable")
                .register(meterRegistry);
    }

    /**
     * Counts one request in the current one-minute window of {@code bucket}/{@code id}.
     *
     * @param bucket the bucket name (write, read, redirect)
     * @param id     the identifier inside the bucket (an API key id or an HMAC of the client IP)
     * @param limit  the number of requests allowed per minute
     */
    public Decision check(String bucket, String id, int limit) {
        return check(bucket, id, limit, WINDOW_SECONDS);
    }

    /**
     * Counts one request in the current window of {@code windowSeconds} seconds of {@code bucket}/{@code id}.
     *
     * @param windowSeconds the window length in seconds (3600 for an hourly limit)
     */
    public Decision check(String bucket, String id, int limit, long windowSeconds) {
        String key = key(bucket, id, clock.instant().getEpochSecond() / windowSeconds);
        try {
            List<?> result = redis.execute(SCRIPT, List.of(key), String.valueOf(windowSeconds));
            if (result == null || result.size() < 2) {
                throw new IllegalStateException("Unexpected rate limit script result");
            }
            long count = ((Number) result.get(0)).longValue();
            long ttl = ((Number) result.get(1)).longValue();
            long retryAfter = ttl > 0 ? ttl : windowSeconds;
            boolean allowed = count <= limit;
            if (!allowed && !COUNTED_BY_FILTER.contains(bucket)) {
                meterRegistry.counter("ratelimit.rejected", "bucket", bucket).increment();
            }
            return new Decision(allowed, count, retryAfter);
        } catch (RuntimeException ex) {
            failOpen.increment();
            log.warn("Rate limit check failed ({}); allowing the request", ex.getClass().getSimpleName());
            return Decision.failOpen();
        }
    }

    /**
     * Gives back one reservation made by {@link #check(String, String, int, long)} in the current window:
     * atomically decrements the counter only when it exists and is above 0. A missing key is a no-op. Redis
     * errors are counted in {@code ratelimit.failopen} and logged by exception type; they never propagate.
     *
     * @param windowSeconds the same window length that was used for the check
     */
    public void refund(String bucket, String id, long windowSeconds) {
        String key = key(bucket, id, clock.instant().getEpochSecond() / windowSeconds);
        try {
            redis.execute(REFUND_SCRIPT, List.of(key));
        } catch (RuntimeException ex) {
            failOpen.increment();
            log.warn("Rate limit refund failed ({}); ignoring", ex.getClass().getSimpleName());
        }
    }

    static String key(String bucket, String id, long window) {
        return KEY_PREFIX + bucket + ":" + id + ":" + window;
    }

    @SuppressWarnings("rawtypes")
    private static RedisScript<List> loadScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("scripts/rate_limit.lua")));
        script.setResultType(List.class);
        return script;
    }

    private static RedisScript<Long> loadRefundScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("scripts/rate_limit_refund.lua")));
        script.setResultType(Long.class);
        return script;
    }

    /**
     * The outcome of one check.
     *
     * @param allowed           whether the request may proceed
     * @param count             the requests counted in the window so far (0 when failing open)
     * @param retryAfterSeconds seconds until the window resets (the counter's TTL)
     */
    public record Decision(boolean allowed, long count, long retryAfterSeconds) {

        static Decision failOpen() {
            return new Decision(true, 0, 0);
        }
    }
}
