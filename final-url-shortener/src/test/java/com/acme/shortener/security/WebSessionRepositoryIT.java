package com.acme.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.shortener.MutableClock;
import com.acme.shortener.TestcontainersConfiguration;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.test.context.ActiveProfiles;

/** NFR-4: Redis-backed web sessions with idle and absolute timeouts, revocation, epoch and hashed storage. */
@SpringBootTest
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, WebSessionRepositoryIT.ClockTestConfiguration.class})
class WebSessionRepositoryIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.now());
        }
    }

    @Autowired
    WebSessionRepository repository;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MutableClock clock;

    @Autowired
    JdbcTemplate jdbc;

    private static MockHttpServletRequest requestWith(String sessionId) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/app/links/new");
        request.setCookies(new Cookie(WebSessionRepository.COOKIE_NAME, sessionId));
        return request;
    }

    private SecurityContext load(String sessionId) {
        return repository.loadDeferredContext(requestWith(sessionId)).get();
    }

    private static String redisKey(String sessionId) {
        return WebSessionRepository.KEY_PREFIX + WebSessionRepository.sha256(sessionId);
    }

    private void setEpoch(long accountId, Long epoch) {
        jdbc.update("UPDATE api_keys SET session_epoch = ? WHERE id = ?", epoch, accountId);
    }

    @Test
    void createThenLoadReturnsThePrincipalAndRole() {
        CreatedApiKey key = apiKeyService.create("marketing", Role.CLIENT);
        String id = repository.create(key.key().id());

        SecurityContext context = load(id);

        Authentication authentication = context.getAuthentication();
        assertThat(authentication).isNotNull();
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getPrincipal())
                .isEqualTo(new ApiKeyPrincipal(key.key().id(), "marketing", Role.CLIENT));
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_CLIENT");
        assertThat(repository.containsContext(requestWith(id))).isTrue();
    }

    @Test
    void storedRedisKeyIsTheSha256AndNeverContainsTheRawId() {
        CreatedApiKey key = apiKeyService.create("support", Role.OPERATOR);
        String id = repository.create(key.key().id());

        assertThat(id).matches("[A-Za-z0-9_-]{43}");
        String expected = redisKey(id);
        assertThat(expected).matches("websession:[0-9a-f]{64}");
        assertThat(redis.hasKey(expected)).isTrue();
        Set<String> keys = redis.keys("websession:*");
        assertThat(keys).contains(expected);
        assertThat(keys).noneMatch(k -> k.contains(id));
        assertThat(redis.<String, String>opsForHash().entries(expected))
                .containsOnlyKeys("keyId", "epoch", "createdAt", "lastSeenAt")
                .containsEntry("keyId", String.valueOf(key.key().id()))
                .containsEntry("epoch", "0")
                .doesNotContainValue(id);
    }

    @Test
    void matchingEpochKeepsTheSessionValid() {
        CreatedApiKey key = apiKeyService.create("epoch-match", Role.CLIENT);
        setEpoch(key.key().id(), 3L);
        String id = repository.create(key.key().id(), 3L);

        assertThat(redis.<String, String>opsForHash().get(redisKey(id), "epoch")).isEqualTo("3");
        assertThat(load(id).getAuthentication()).isNotNull();
        assertThat(load(id).getAuthentication()).isNotNull();
    }

    @Test
    void singleArgumentCreateUsesTheAccountsCurrentEpoch() {
        CreatedApiKey key = apiKeyService.create("epoch-lookup", Role.CLIENT);
        setEpoch(key.key().id(), 5L);
        String id = repository.create(key.key().id());

        assertThat(redis.<String, String>opsForHash().get(redisKey(id), "epoch")).isEqualTo("5");
        assertThat(load(id).getAuthentication()).isNotNull();
    }

    @Test
    void epochMismatchInvalidatesAndDeletesTheSession() {
        CreatedApiKey key = apiKeyService.create("epoch-mismatch", Role.CLIENT);
        String old = repository.create(key.key().id(), 0L);
        assertThat(load(old).getAuthentication()).isNotNull();

        setEpoch(key.key().id(), 1L); // a password change bumps the epoch

        assertThat(load(old).getAuthentication()).isNull();
        assertThat(redis.hasKey(redisKey(old))).isFalse();
        assertThat(repository.containsContext(requestWith(old))).isFalse();

        // A session created with the new epoch is valid.
        String fresh = repository.create(key.key().id(), 1L);
        assertThat(load(fresh).getAuthentication()).isNotNull();
    }

    @Test
    void nullAccountEpochCountsAsZero() {
        CreatedApiKey key = apiKeyService.create("epoch-null", Role.CLIENT);
        setEpoch(key.key().id(), null);
        Long stored = jdbc.queryForObject("SELECT session_epoch FROM api_keys WHERE id = ?", Long.class,
                key.key().id());
        assertThat(stored).isNull();

        String zero = repository.create(key.key().id(), 0L);
        String one = repository.create(key.key().id(), 1L);

        assertThat(load(zero).getAuthentication()).isNotNull();
        assertThat(load(one).getAuthentication()).isNull();
    }

    @Test
    void idleSessionExpiresAfter31Minutes() {
        CreatedApiKey key = apiKeyService.create("idle", Role.CLIENT);
        String id = repository.create(key.key().id());
        String redisKey = redisKey(id);

        // The Redis TTL is the 30-minute idle timeout.
        Long ttl = redis.getExpire(redisKey, TimeUnit.MILLISECONDS);
        assertThat(ttl).isBetween(Duration.ofMinutes(29).toMillis(), Duration.ofMinutes(30).toMillis());

        // Activity within the idle timeout slides it.
        clock.advance(Duration.ofMinutes(29));
        assertThat(load(id).getAuthentication()).isNotNull();
        assertThat(redis.getExpire(redisKey, TimeUnit.MILLISECONDS))
                .isBetween(Duration.ofMinutes(29).toMillis(), Duration.ofMinutes(30).toMillis());

        clock.advance(Duration.ofMinutes(31));
        assertThat(load(id).getAuthentication()).isNull();
        assertThat(redis.hasKey(redisKey)).isFalse();
        assertThat(repository.containsContext(requestWith(id))).isFalse();
    }

    @Test
    void sessionExpiresAfter8HoursDespiteActivity() {
        CreatedApiKey key = apiKeyService.create("busy", Role.CLIENT);
        String id = repository.create(key.key().id());
        String redisKey = redisKey(id);

        // 16 x 29 min = 7 h 44 min of continuous activity.
        for (int i = 0; i < 16; i++) {
            clock.advance(Duration.ofMinutes(29));
            assertThat(load(id).getAuthentication()).as("request %d", i).isNotNull();
        }
        // Near the end of the lifetime the TTL never exceeds the remaining absolute lifetime.
        assertThat(redis.getExpire(redisKey, TimeUnit.MILLISECONDS))
                .isLessThanOrEqualTo(Duration.ofMinutes(16).toMillis());

        clock.advance(Duration.ofMinutes(17)); // 8 h 1 min after creation, last activity 17 min ago
        assertThat(load(id).getAuthentication()).isNull();
        assertThat(redis.hasKey(redisKey)).isFalse();
    }

    @Test
    void revokedKeyYieldsAnEmptyContextAndDeletesTheRecord() {
        CreatedApiKey key = apiKeyService.create("leaver", Role.CLIENT);
        String id = repository.create(key.key().id());
        assertThat(load(id).getAuthentication()).isNotNull();

        apiKeyService.revoke(key.key().id());

        assertThat(load(id).getAuthentication()).isNull();
        assertThat(redis.hasKey(redisKey(id))).isFalse();
    }

    @Test
    void deleteRemovesTheRecord() {
        CreatedApiKey key = apiKeyService.create("signout", Role.CLIENT);
        String id = repository.create(key.key().id());
        assertThat(redis.hasKey(redisKey(id))).isTrue();

        repository.delete(id);

        assertThat(redis.hasKey(redisKey(id))).isFalse();
        assertThat(load(id).getAuthentication()).isNull();
    }

    @Test
    void twoCreatesGiveDistinctIds() {
        CreatedApiKey key = apiKeyService.create("twice", Role.CLIENT);
        String first = repository.create(key.key().id());
        String second = repository.create(key.key().id());

        assertThat(first).isNotEqualTo(second);
        assertThat(redisKey(first)).isNotEqualTo(redisKey(second));
    }

    @Test
    void requestWithoutOrWithUnknownCookieHasNoContext() {
        assertThat(repository.loadDeferredContext(new MockHttpServletRequest()).get().getAuthentication()).isNull();
        assertThat(load("unknown-session-id").getAuthentication()).isNull();
        assertThat(repository.containsContext(new MockHttpServletRequest())).isFalse();
    }
}
