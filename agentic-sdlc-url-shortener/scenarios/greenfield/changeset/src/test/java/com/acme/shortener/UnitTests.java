package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.acme.shortener.error.ShortenerException;
import com.acme.shortener.service.ClickAnonymizer;
import com.acme.shortener.service.CodeGenerator;
import com.acme.shortener.service.LruCache;
import com.acme.shortener.service.TokenBucketRateLimiter;
import com.acme.shortener.validation.UrlValidator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Fast unit tests for the framework-free components. */
class UnitTests {

    @Nested
    class Codes {
        @Test
        void generatesUniqueBase62Codes() {
            CodeGenerator gen = new CodeGenerator();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < 1000; i++) {
                String code = gen.next(7);
                assertThat(code).hasSize(7).matches("[A-Za-z0-9]+");
                seen.add(code);
            }
            assertThat(seen).hasSize(1000);
            assertThatThrownBy(() -> gen.next(3)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Urls {
        @ParameterizedTest
        @ValueSource(strings = {"https://example.com", "http://example.com:8080/x?y=1#z", "https://sub.example.co.uk/"})
        void accepts(String url) {
            assertThat(UrlValidator.validateUrl(url, 2048, "sho.rt", true)).isEqualTo(url);
        }

        @ParameterizedTest
        @ValueSource(strings = {"http://10.0.0.1/", "http://[::1]/", "http://localhost/", "http://metadata.internal/",
                "http://192.168.1.1/", "http://169.254.169.254/latest", "http://[fd00::1]/", "data:text/html,hi"})
        void rejectsPrivateAndNonHttp(String url) {
            assertThatThrownBy(() -> UrlValidator.validateUrl(url, 2048, "sho.rt", true))
                    .isInstanceOf(ShortenerException.InvalidUrl.class);
        }

        @Test
        void privateAllowedWhenBlockingDisabled() {
            assertThat(UrlValidator.validateUrl("http://10.0.0.1/", 2048, null, false)).isNotNull();
        }

        @Test
        void enforcesLength() {
            assertThatThrownBy(() -> UrlValidator.validateUrl("https://example.com/" + "a".repeat(100), 50, null, true))
                    .isInstanceOf(ShortenerException.InvalidUrl.class);
        }
    }

    @Nested
    class RateLimiting {
        @Test
        void bucketRefillsOverTime() {
            AtomicLong now = new AtomicLong();
            TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(60, 2, now::get);
            limiter.acquire("a");
            limiter.acquire("a");
            assertThatThrownBy(() -> limiter.acquire("a"))
                    .isInstanceOfSatisfying(ShortenerException.RateLimited.class,
                            e -> assertThat(e.retryAfterSeconds()).isEqualTo(1));
            limiter.acquire("b"); // buckets are per key
            now.addAndGet(1_000_000_000L);
            limiter.acquire("a");
        }

        @Test
        void zeroRateDisablesLimiting() {
            TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(0);
            for (int i = 0; i < 100; i++) {
                limiter.acquire("a");
            }
        }
    }

    @Nested
    class Caching {
        @Test
        void evictsLeastRecentlyUsed() {
            LruCache<String, Integer> cache = new LruCache<>(2);
            cache.put("a", 1);
            cache.put("b", 2);
            assertThat(cache.get("a")).contains(1);
            cache.put("c", 3);
            assertThat(cache.get("b")).isEmpty();
            assertThat(cache.get("a")).contains(1);
            cache.invalidate("a");
            assertThat(cache.get("a")).isEmpty();
        }
    }

    @Nested
    class Privacy {
        final ClickAnonymizer anonymizer = new ClickAnonymizer("k");
        final Instant day1 = Instant.parse("2026-01-02T12:00:00Z");

        @Test
        void visitorIdIsStablePerDayAndNotTheRawIp() {
            String id = anonymizer.visitorId("203.0.113.7", "UA", day1);
            assertThat(id).isEqualTo(anonymizer.visitorId("203.0.113.7", "UA", day1.plusSeconds(3600)))
                    .doesNotContain("203.0.113.7").hasSize(32);
            assertThat(anonymizer.visitorId("203.0.113.7", "UA", day1.plusSeconds(86_400))).isNotEqualTo(id);
            assertThat(anonymizer.visitorId(null, "UA", day1)).isNull();
        }

        @Test
        void referrerKeepsHostOnly() {
            assertThat(ClickAnonymizer.referrerHost("https://News.Example.org/p?email=a@b.c")).isEqualTo("news.example.org");
            assertThat(ClickAnonymizer.referrerHost("not a url")).isNull();
            assertThat(ClickAnonymizer.referrerHost(null)).isNull();
        }
    }
}
