package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.error.ErrorEnvelopeWriter;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies the shared rate limits before any controller runs, so a rejected request creates, deletes or
 * clicks nothing. Registered in the security chain right after the API key filter:
 * <ul>
 *   <li>{@code write}: POST/PUT/PATCH/DELETE {@code /api/**} per API key id ({@code writePerMinute});</li>
 *   <li>{@code read}: GET/HEAD {@code /api/**} per API key id ({@code readPerMinute});</li>
 *   <li>{@code redirect}: GET/HEAD {@code /{code}} per client IP ({@code redirectPerMinute}). The Redis key
 *       holds only an HMAC of the IP; the IP is never logged or persisted.</li>
 * </ul>
 * Probes, actuator and API docs are never limited. Unauthenticated API requests are left to the
 * authorization rules (401). Over the limit: 429 RATE_LIMITED with {@code Retry-After} = the counter's TTL.
 * The {@code ratelimit.rejected} counters are registered up front (at zero) for every bucket, so they are
 * exported before the first rejection and Prometheus {@code rate()}/{@code increase()} see the first one.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    public static final String BUCKET_WRITE = "write";
    public static final String BUCKET_READ = "read";
    public static final String BUCKET_REDIRECT = "redirect";

    static final String REJECTED_METRIC = "ratelimit.rejected";

    private static final Pattern CODE_PATH = Pattern.compile("^/[A-Za-z0-9_-]{3,32}$");

    private final RedisRateLimiter limiter;
    private final ShortenerProperties.RateLimit limits;
    private final ErrorEnvelopeWriter envelopeWriter;
    private final MeterRegistry meterRegistry;
    private final ClientAddressHasher hasher;

    public RateLimitFilter(RedisRateLimiter limiter, ShortenerProperties properties, ErrorEnvelopeWriter envelopeWriter,
            MeterRegistry meterRegistry) {
        this(limiter, properties, envelopeWriter, meterRegistry, new ClientAddressHasher(properties));
    }

    public RateLimitFilter(RedisRateLimiter limiter, ShortenerProperties properties, ErrorEnvelopeWriter envelopeWriter,
            MeterRegistry meterRegistry, ClientAddressHasher hasher) {
        this.limiter = limiter;
        this.limits = properties.rateLimit();
        this.envelopeWriter = envelopeWriter;
        this.meterRegistry = meterRegistry;
        this.hasher = hasher;
        for (String bucket : List.of(BUCKET_WRITE, BUCKET_READ, BUCKET_REDIRECT)) {
            rejectedCounter(bucket);
        }
    }

    /** The bucket a request is counted in, its identifier and its per-minute limit. */
    public record Bucket(String name, String id, int limit) {
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<Bucket> bucket = select(request);
        if (bucket.isPresent()) {
            Bucket b = bucket.get();
            Decision decision = limiter.check(b.name(), b.id(), b.limit());
            if (!decision.allowed()) {
                rejectedCounter(b.name()).increment();
                long retryAfter = Math.max(1, decision.retryAfterSeconds());
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
                envelopeWriter.write(response, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                        "Rate limit exceeded, retry later");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private Counter rejectedCounter(String bucket) {
        return Counter.builder(REJECTED_METRIC)
                .description("Requests rejected with 429 by the rate limiter")
                .tag("bucket", bucket)
                .register(meterRegistry);
    }

    /** Chooses the bucket of a request, or empty when it is not rate limited. */
    Optional<Bucket> select(HttpServletRequest request) {
        String path = path(request);
        if (isExcluded(path)) {
            return Optional.empty();
        }
        String method = request.getMethod();
        if (path.equals("/api") || path.startsWith("/api/")) {
            Optional<ApiKeyPrincipal> principal = currentPrincipal();
            if (principal.isEmpty()) {
                return Optional.empty();
            }
            String keyId = String.valueOf(principal.get().id());
            return switch (method) {
                case "POST", "PUT", "PATCH", "DELETE" ->
                        Optional.of(new Bucket(BUCKET_WRITE, keyId, limits.writePerMinute()));
                case "GET", "HEAD" -> Optional.of(new Bucket(BUCKET_READ, keyId, limits.readPerMinute()));
                default -> Optional.empty();
            };
        }
        if (("GET".equals(method) || "HEAD".equals(method)) && CODE_PATH.matcher(path).matches()) {
            String ip = request.getRemoteAddr();
            return Optional.of(new Bucket(BUCKET_REDIRECT, hashIp(ip), limits.redirectPerMinute()));
        }
        return Optional.empty();
    }

    static boolean isExcluded(String path) {
        return path.equals("/healthz") || path.equals("/readyz")
                || path.equals("/actuator") || path.startsWith("/actuator/")
                || path.equals("/v3/api-docs") || path.startsWith("/v3/api-docs/")
                || path.startsWith("/v3/api-docs.")
                || path.equals("/swagger-ui.html") || path.equals("/swagger-ui") || path.startsWith("/swagger-ui/")
                || path.equals("/error");
    }

    /** HMAC of the client IP, so the Redis key never contains the IP itself. */
    String hashIp(String ip) {
        return hasher.hash(ip);
    }

    private static Optional<ApiKeyPrincipal> currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof ApiKeyPrincipal principal) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }

    private static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }
}
