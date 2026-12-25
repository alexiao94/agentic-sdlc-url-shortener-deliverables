package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Link;
import com.acme.shortener.domain.RedirectTarget;
import com.acme.shortener.repository.LinkRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/** REQ-6, NFR-2: hit, miss and fallback logic of the redirect cache. */
class RedirectCacheTest {

    private static final String CODE = "aB3dE5f";
    private static final String TARGET = "https://example.com/a";

    private StringRedisTemplate redis;
    private HashOperations<String, Object, Object> hashOps;
    private LinkRepository repository;
    private SimpleMeterRegistry meters;
    private RedirectCache cache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        hashOps = mock(HashOperations.class);
        when(redis.<Object, Object>opsForHash()).thenReturn(hashOps);
        repository = mock(LinkRepository.class);
        meters = new SimpleMeterRegistry();
        ShortenerProperties properties = new ShortenerProperties("http://localhost", "secret", "pepper", null,
                new ShortenerProperties.RateLimit(60, 600, 300),
                new ShortenerProperties.Analytics(100_000, 1_000_000, 500), Duration.ofMinutes(10),
                List.of("api"), new ShortenerProperties.Geoip(null));
        cache = new RedirectCache(redis, repository, properties, meters);
    }

    private double count(String name) {
        return meters.counter(name).count();
    }

    private static Link link(Instant expiresAt) {
        return new Link(1L, CODE, TARGET, 9L, false, expiresAt, Instant.now(), null);
    }

    @Test
    void hitIsServedFromRedisWithoutDatabase() {
        Instant expiresAt = Instant.parse("2099-01-01T00:00:00Z");
        when(hashOps.entries("r:" + CODE))
                .thenReturn(Map.of("targetUrl", TARGET, "expiresAt", expiresAt.toString()));

        Optional<RedirectTarget> target = cache.resolve(CODE);

        assertThat(target).contains(new RedirectTarget(TARGET, expiresAt));
        assertThat(count("redirect.cache.hits")).isEqualTo(1);
        assertThat(count("redirect.cache.misses")).isZero();
        verify(repository, never()).findActiveByCode(anyString());
    }

    @Test
    void hitWithoutExpiryHasNullExpiresAt() {
        when(hashOps.entries("r:" + CODE)).thenReturn(Map.of("targetUrl", TARGET, "expiresAt", ""));

        assertThat(cache.resolve(CODE)).contains(new RedirectTarget(TARGET, null));
    }

    @Test
    void missFallsBackToDatabaseAndPopulatesCacheWithTtl() {
        when(hashOps.entries("r:" + CODE)).thenReturn(Map.of());
        Instant expiresAt = Instant.parse("2099-01-01T00:00:00Z");
        when(repository.findActiveByCode(CODE)).thenReturn(Optional.of(link(expiresAt)));

        Optional<RedirectTarget> target = cache.resolve(CODE);

        assertThat(target).contains(new RedirectTarget(TARGET, expiresAt));
        assertThat(count("redirect.cache.misses")).isEqualTo(1);
        assertThat(count("redirect.cache.hits")).isZero();
        verify(redis).execute(any(RedisScript.class), eq(List.of("r:" + CODE)), eq(TARGET),
                eq(expiresAt.toString()), eq(String.valueOf(Duration.ofMinutes(10).toMillis())));
    }

    @Test
    void missOfUnknownCodeReturnsEmptyAndCachesNothing() {
        when(hashOps.entries("r:" + CODE)).thenReturn(Map.of());
        when(repository.findActiveByCode(CODE)).thenReturn(Optional.empty());

        assertThat(cache.resolve(CODE)).isEmpty();
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void redisFailureFallsBackToDatabaseAndCountsFailure() {
        when(hashOps.entries("r:" + CODE)).thenThrow(new RedisConnectionFailureException("down"));
        when(repository.findActiveByCode(CODE)).thenReturn(Optional.of(link(null)));

        Optional<RedirectTarget> target = cache.resolve(CODE);

        assertThat(target).contains(new RedirectTarget(TARGET, null));
        assertThat(count("redirect.cache.failures")).isEqualTo(1);
        assertThat(count("redirect.cache.misses")).isZero();
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void cacheWriteFailureStillReturnsDatabaseValue() {
        when(hashOps.entries("r:" + CODE)).thenReturn(Map.of());
        when(repository.findActiveByCode(CODE)).thenReturn(Optional.of(link(null)));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThat(cache.resolve(CODE)).contains(new RedirectTarget(TARGET, null));
        assertThat(count("redirect.cache.failures")).isEqualTo(1);
    }

    @Test
    void corruptEntryIsTreatedAsMiss() {
        when(hashOps.entries("r:" + CODE)).thenReturn(Map.of("targetUrl", TARGET, "expiresAt", "garbage"));
        when(repository.findActiveByCode(CODE)).thenReturn(Optional.of(link(null)));

        assertThat(cache.resolve(CODE)).contains(new RedirectTarget(TARGET, null));
        assertThat(count("redirect.cache.misses")).isEqualTo(1);
    }

    @Test
    void evictDeletesKey() {
        cache.evict(CODE);

        verify(redis).delete("r:" + CODE);
        assertThat(count("cache.evict.failed")).isZero();
    }

    @Test
    void evictRetriesOnceThenSucceeds() {
        when(redis.delete("r:" + CODE)).thenThrow(new RedisConnectionFailureException("blip")).thenReturn(true);

        cache.evict(CODE);

        verify(redis, times(2)).delete("r:" + CODE);
        assertThat(count("cache.evict.failed")).isZero();
    }

    @Test
    void evictFailingTwiceIsCountedAndNotThrown() {
        when(redis.delete("r:" + CODE)).thenThrow(new RedisConnectionFailureException("down"));

        cache.evict(CODE);

        verify(redis, times(2)).delete("r:" + CODE);
        assertThat(count("cache.evict.failed")).isEqualTo(1);
    }

    @Test
    void expiryIsDecidedAgainstExpiresAt() {
        Instant expiresAt = Instant.parse("2030-01-01T00:00:00Z");
        RedirectTarget target = new RedirectTarget(TARGET, expiresAt);
        assertThat(target.isExpiredAt(expiresAt.minusMillis(1))).isFalse();
        assertThat(target.isExpiredAt(expiresAt)).isTrue();
        assertThat(new RedirectTarget(TARGET, null).isExpiredAt(Instant.MAX)).isFalse();
    }
}
