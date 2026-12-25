package com.acme.shortener.security;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.service.ApiKeyService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.DeferredSecurityContext;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.HttpRequestResponseHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

/**
 * Web-interface sessions stored in Redis, shared by all instances; no {@link jakarta.servlet.http.HttpSession}
 * is ever created. The browser holds a random session id in the {@value #COOKIE_NAME} cookie; Redis holds
 * only {@code websession:{sha256(id)}}, a hash with {@code keyId}, {@code epoch}, {@code createdAt} and
 * {@code lastSeenAt} (epoch millis). Each load runs one Lua script ({@code scripts/web_session.lua}) that
 * enforces the absolute lifetime and the idle timeout and slides the TTL. The account is then re-checked:
 * revocation, or a session epoch that differs from the account's current {@code session_epoch} (NULL counts
 * as 0, bumped on a password change), ends the session on the next request. Session ids and keys are never
 * logged; Redis failures are counted in {@code web.session.failures}, logged by exception type and rethrown
 * as a {@link DataAccessException}.
 */
@Component
public class WebSessionRepository implements SecurityContextRepository {

    public static final String COOKIE_NAME = "SHORTENER_SESSION";
    static final String KEY_PREFIX = "websession:";
    private static final int ID_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ID_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private static final RedisScript<String> LOAD_SCRIPT = loadScript();
    private static final RedisScript<Long> CREATE_SCRIPT = new DefaultRedisScript<>(
            "redis.call('HSET', KEYS[1], 'keyId', ARGV[1], 'createdAt', ARGV[2], 'lastSeenAt', ARGV[2], "
                    + "'epoch', ARGV[4]) "
                    + "redis.call('PEXPIRE', KEYS[1], ARGV[3]) return 1",
            Long.class);

    private static final Logger log = LoggerFactory.getLogger(WebSessionRepository.class);

    private final StringRedisTemplate redis;
    private final ApiKeyService apiKeyService;
    private final Clock clock;
    private final Duration idleTimeout;
    private final Duration maxLifetime;
    private final Counter failures;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    public WebSessionRepository(StringRedisTemplate redis, ApiKeyService apiKeyService, Clock clock,
            ShortenerProperties properties, MeterRegistry meterRegistry) {
        this.redis = redis;
        this.apiKeyService = apiKeyService;
        this.clock = clock;
        this.idleTimeout = properties.web().sessionIdleTimeout();
        this.maxLifetime = properties.web().sessionMaxLifetime();
        this.failures = Counter.builder("web.session.failures")
                .description("Web session store operations that failed because Redis was unavailable")
                .register(meterRegistry);
    }

    /**
     * Starts a new session for the account with the account's current session epoch (looked up; 0 when the
     * account is unknown) and returns its raw id.
     */
    public String create(long keyId) {
        long epoch = apiKeyService.findActive(keyId).map(ApiKey::sessionEpoch).orElse(0L);
        return create(keyId, epoch);
    }

    /** Starts a new session bound to {@code epoch} and returns its raw id (always fresh: prevents fixation). */
    public String create(long accountId, long epoch) {
        byte[] bytes = new byte[ID_BYTES];
        RANDOM.nextBytes(bytes);
        String id = ID_ENCODER.encodeToString(bytes);
        String now = String.valueOf(clock.millis());
        redisCall(() -> redis.execute(CREATE_SCRIPT, List.of(redisKey(id)), String.valueOf(accountId), now,
                String.valueOf(idleTimeout.toMillis()), String.valueOf(epoch)));
        return id;
    }

    /** Removes the session record; unknown or null ids are ignored. */
    public void delete(String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        redisCall(() -> redis.delete(redisKey(id)));
    }

    /**
     * The authenticated principal of a live session with an active account whose session epoch matches,
     * refreshing its idle timeout.
     */
    public Optional<ApiKeyPrincipal> resolve(String id) {
        if (id == null || id.isEmpty()) {
            return Optional.empty();
        }
        String key = redisKey(id);
        String loaded = redisCall(() -> redis.execute(LOAD_SCRIPT, List.of(key), String.valueOf(clock.millis()),
                String.valueOf(idleTimeout.toMillis()), String.valueOf(maxLifetime.toMillis())));
        if (loaded == null) {
            return Optional.empty();
        }
        Optional<ApiKey> apiKey;
        long sessionEpoch;
        try {
            int sep = loaded.indexOf('|');
            String keyId = sep < 0 ? loaded : loaded.substring(0, sep);
            sessionEpoch = sep < 0 ? 0L : Long.parseLong(loaded.substring(sep + 1));
            apiKey = apiKeyService.findActive(Long.parseLong(keyId));
        } catch (NumberFormatException ex) {
            apiKey = Optional.empty();
            sessionEpoch = 0L;
        }
        if (apiKey.isEmpty() || apiKey.get().sessionEpoch() != sessionEpoch) {
            redisCall(() -> redis.delete(key));
            return Optional.empty();
        }
        ApiKey found = apiKey.get();
        return Optional.of(new ApiKeyPrincipal(found.id(), found.owner(), found.role()));
    }

    /** The session id carried by the request's {@value #COOKIE_NAME} cookie, if any. */
    public static Optional<String> sessionId(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        for (Cookie cookie : cookies) {
            if (COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isEmpty()) {
                return Optional.of(cookie.getValue());
            }
        }
        return Optional.empty();
    }

    @Override
    public DeferredSecurityContext loadDeferredContext(HttpServletRequest request) {
        return new DeferredSecurityContext() {
            private SecurityContext context;

            @Override
            public SecurityContext get() {
                if (context == null) {
                    context = contextFor(request);
                }
                return context;
            }

            @Override
            public boolean isGenerated() {
                return get().getAuthentication() == null;
            }
        };
    }

    @Deprecated
    public SecurityContext loadContext(HttpRequestResponseHolder requestResponseHolder) {
        return contextFor(requestResponseHolder.getRequest());
    }

    /** No-op: sessions are created explicitly at sign-in through {@link #create(long, long)}. */
    @Override
    public void saveContext(SecurityContext context, HttpServletRequest request, HttpServletResponse response) {
        // Intentionally empty.
    }

    @Override
    public boolean containsContext(HttpServletRequest request) {
        return sessionId(request).flatMap(this::resolve).isPresent();
    }

    private SecurityContext contextFor(HttpServletRequest request) {
        SecurityContext context = contextHolder.createEmptyContext();
        sessionId(request).flatMap(this::resolve).ifPresent(principal -> context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + principal.role().name())))));
        return context;
    }

    private <T> T redisCall(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException ex) {
            failures.increment();
            log.warn("Web session store operation failed ({})", ex.getClass().getSimpleName());
            if (ex instanceof DataAccessException dataAccess) {
                throw dataAccess;
            }
            throw new DataAccessResourceFailureException("Web session store unavailable", ex);
        }
    }

    /** {@code websession:} plus the hex SHA-256 of the raw id; the raw id is never stored. */
    static String redisKey(String id) {
        return KEY_PREFIX + sha256(id);
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private static RedisScript<String> loadScript() {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("scripts/web_session.lua")));
        script.setResultType(String.class);
        return script;
    }
}
