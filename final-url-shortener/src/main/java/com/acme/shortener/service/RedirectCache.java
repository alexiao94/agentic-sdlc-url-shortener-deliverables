package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.RedirectTarget;
import com.acme.shortener.repository.LinkRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * Redirect cache in Redis: hash {@code r:{code}} with only {@code targetUrl} and {@code expiresAt}, with a
 * TTL. On a miss or any Redis error the link is read from PostgreSQL, so a Redis outage never fails a
 * redirect. Expiry is not decided here: callers check {@link RedirectTarget#isExpiredAt} on every hit.
 * Logs never contain request data; Redis failures are logged by exception type only.
 */
@Service
public class RedirectCache {

    static final String KEY_PREFIX = "r:";
    static final String FIELD_TARGET_URL = "targetUrl";
    static final String FIELD_EXPIRES_AT = "expiresAt";
    /** Empty value of {@code expiresAt} meaning "never expires". */
    static final String NO_EXPIRY = "";

    /** HSET both fields and set the TTL atomically, so no entry ever lives without a TTL. */
    private static final RedisScript<Long> PUT_SCRIPT = new DefaultRedisScript<>(
            "redis.call('HSET', KEYS[1], '" + FIELD_TARGET_URL + "', ARGV[1], '" + FIELD_EXPIRES_AT + "', ARGV[2]) "
                    + "redis.call('PEXPIRE', KEYS[1], ARGV[3]) "
                    + "return 1",
            Long.class);

    private static final Logger log = LoggerFactory.getLogger(RedirectCache.class);

    private final StringRedisTemplate redis;
    private final LinkRepository repository;
    private final Duration ttl;
    private final Counter hits;
    private final Counter misses;
    private final Counter failures;
    private final Counter evictFailures;

    public RedirectCache(StringRedisTemplate redis, LinkRepository repository, ShortenerProperties properties,
            MeterRegistry meterRegistry) {
        this.redis = redis;
        this.repository = repository;
        this.ttl = properties.redirectCacheTtl();
        this.hits = Counter.builder("redirect.cache.hits")
                .description("Redirect lookups served from the Redis cache").register(meterRegistry);
        this.misses = Counter.builder("redirect.cache.misses")
                .description("Redirect lookups not found in the Redis cache").register(meterRegistry);
        this.failures = Counter.builder("redirect.cache.failures")
                .description("Redis errors in the redirect cache (lookup fell back to PostgreSQL)")
                .register(meterRegistry);
        this.evictFailures = Counter.builder("cache.evict.failed")
                .description("Redirect cache evictions that failed after a retry").register(meterRegistry);
    }

    /**
     * The redirect target of a non-deleted link (expired links included), from the cache or PostgreSQL.
     */
    public Optional<RedirectTarget> resolve(String code) {
        boolean redisAvailable = true;
        try {
            Map<Object, Object> entry = redis.opsForHash().entries(key(code));
            RedirectTarget cached = fromEntry(entry);
            if (cached != null) {
                hits.increment();
                return Optional.of(cached);
            }
            misses.increment();
        } catch (RuntimeException ex) {
            redisAvailable = false;
            failures.increment();
            log.warn("Redirect cache lookup failed ({}); falling back to PostgreSQL", ex.getClass().getSimpleName());
        }
        Optional<RedirectTarget> target = repository.findActiveByCode(code).map(RedirectTarget::of);
        if (redisAvailable) {
            target.ifPresent(value -> put(code, value));
        }
        return target;
    }

    /**
     * Removes the cache entry of a link, retrying once. A failure is counted and logged but not thrown: the
     * database write already happened and the TTL bounds the staleness.
     */
    public void evict(String code) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                redis.delete(key(code));
                return;
            } catch (RuntimeException ex) {
                if (attempt == 2) {
                    evictFailures.increment();
                    failures.increment();
                    log.error("Redirect cache eviction failed after retry ({}); entry expires with its TTL",
                            ex.getClass().getSimpleName());
                } else {
                    log.warn("Redirect cache eviction failed ({}); retrying", ex.getClass().getSimpleName());
                }
            }
        }
    }

    private void put(String code, RedirectTarget target) {
        try {
            String expiresAt = target.expiresAt() == null ? NO_EXPIRY : target.expiresAt().toString();
            redis.execute(PUT_SCRIPT, List.of(key(code)), target.targetUrl(), expiresAt,
                    String.valueOf(ttl.toMillis()));
        } catch (RuntimeException ex) {
            failures.increment();
            log.warn("Redirect cache write failed ({})", ex.getClass().getSimpleName());
        }
    }

    /** Parses a cached hash; null when it is absent or unusable (treated as a miss). */
    static RedirectTarget fromEntry(Map<Object, Object> entry) {
        if (entry == null || entry.isEmpty()) {
            return null;
        }
        Object url = entry.get(FIELD_TARGET_URL);
        Object expires = entry.get(FIELD_EXPIRES_AT);
        if (!(url instanceof String targetUrl) || targetUrl.isEmpty() || expires == null) {
            return null;
        }
        String expiresAt = expires.toString();
        if (expiresAt.isEmpty()) {
            return new RedirectTarget(targetUrl, null);
        }
        try {
            return new RedirectTarget(targetUrl, Instant.parse(expiresAt));
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    static String key(String code) {
        return KEY_PREFIX + code;
    }
}
