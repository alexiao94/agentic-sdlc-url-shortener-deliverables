package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Role;
import com.acme.shortener.error.ErrorEnvelopeWriter;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** REQ-10, REQ-11: bucket and key selection, exclusions, 429 response and the rejection metric. */
class RateLimitFilterTest {

    private static final String IP = "198.51.100.23";

    private RedisRateLimiter limiter;
    private SimpleMeterRegistry meterRegistry;
    private RateLimitFilter filter;

    static ShortenerProperties properties(int write, int read, int redirect) {
        return new ShortenerProperties("http://localhost", "analytics-secret", "pepper", null,
                new ShortenerProperties.RateLimit(write, read, redirect),
                new ShortenerProperties.Analytics(100_000, 1_000_000, 500), Duration.ofMinutes(10),
                List.of("api", "healthz", "readyz"), new ShortenerProperties.Geoip(null));
    }

    @BeforeEach
    void setUp() {
        limiter = mock(RedisRateLimiter.class);
        meterRegistry = new SimpleMeterRegistry();
        filter = new RateLimitFilter(limiter, properties(60, 600, 300), new ErrorEnvelopeWriter(), meterRegistry);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(long keyId) {
        ApiKeyPrincipal principal = new ApiKeyPrincipal(keyId, "owner-" + keyId, Role.CLIENT);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                principal, null, List.of(new SimpleGrantedAuthority("ROLE_CLIENT"))));
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr(IP);
        return request;
    }

    @Test
    void writesAreCountedPerKeyIdInTheWriteBucket() {
        authenticate(42);
        for (String method : new String[] {"POST", "DELETE", "PUT", "PATCH"}) {
            Optional<RateLimitFilter.Bucket> bucket = filter.select(request(method, "/api/v1/links/abc"));
            assertThat(bucket).contains(new RateLimitFilter.Bucket("write", "42", 60));
        }
    }

    @Test
    void readsAreCountedPerKeyIdInTheReadBucket() {
        authenticate(42);
        assertThat(filter.select(request("GET", "/api/v1/links/abc")))
                .contains(new RateLimitFilter.Bucket("read", "42", 600));
        assertThat(filter.select(request("HEAD", "/api/v1/links/abc")))
                .contains(new RateLimitFilter.Bucket("read", "42", 600));
    }

    @Test
    void differentKeysGetDifferentIdentifiers() {
        authenticate(1);
        String first = filter.select(request("POST", "/api/v1/links")).orElseThrow().id();
        authenticate(2);
        String second = filter.select(request("POST", "/api/v1/links")).orElseThrow().id();
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void unauthenticatedApiRequestsAreLeftToAuthorization() {
        assertThat(filter.select(request("POST", "/api/v1/links"))).isEmpty();
    }

    @Test
    void redirectsAreCountedPerHashedClientIp() {
        Optional<RateLimitFilter.Bucket> get = filter.select(request("GET", "/my-promo"));
        Optional<RateLimitFilter.Bucket> head = filter.select(request("HEAD", "/my-promo"));
        assertThat(get).isPresent();
        assertThat(get.get().name()).isEqualTo("redirect");
        assertThat(get.get().limit()).isEqualTo(300);
        assertThat(get.get().id()).matches("[0-9a-f]{64}").doesNotContain(IP).doesNotContain("198.51");
        assertThat(head).isEqualTo(get);

        MockHttpServletRequest other = request("GET", "/my-promo");
        other.setRemoteAddr("203.0.113.9");
        assertThat(filter.select(other).orElseThrow().id()).isNotEqualTo(get.get().id());
    }

    @Test
    void probesActuatorAndDocsAreExcluded() {
        authenticate(42);
        for (String path : new String[] {"/healthz", "/readyz", "/actuator/health", "/actuator/health/liveness",
                "/actuator/prometheus", "/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui/index.html",
                "/swagger-ui.html", "/error"}) {
            assertThat(filter.select(request("GET", path))).as(path).isEmpty();
        }
        assertThat(filter.select(request("POST", "/my-promo"))).isEmpty();
    }

    @Test
    void excludedPathsNeverTouchRedis() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request("GET", "/healthz"), new MockHttpServletResponse(), chain);
        filter.doFilter(request("GET", "/readyz"), new MockHttpServletResponse(), new MockFilterChain());
        verifyNoInteractions(limiter);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void overTheLimitReturns429WithRetryAfterAndDoesNotContinue() throws Exception {
        authenticate(7);
        when(limiter.check(eq("write"), eq("7"), anyInt())).thenReturn(new Decision(false, 61, 37));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("POST", "/api/v1/links"), response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("37");
        assertThat(response.getContentAsString()).contains("\"code\":\"RATE_LIMITED\"");
        assertThat(chain.getRequest()).isNull();
        assertThat(meterRegistry.find("ratelimit.rejected").tag("bucket", "write").counter().count())
                .isEqualTo(1);
    }

    @Test
    void withinTheLimitContinuesTheChain() throws Exception {
        when(limiter.check(anyString(), anyString(), anyInt())).thenReturn(new Decision(true, 1, 60));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("GET", "/my-promo"), response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
        verify(limiter).check(eq("redirect"), anyString(), eq(300));
    }

    @Test
    void limitsComeFromConfiguration() {
        RateLimitFilter small = new RateLimitFilter(limiter, properties(3, 4, 5), new ErrorEnvelopeWriter(),
                meterRegistry);
        authenticate(9);
        assertThat(small.select(request("POST", "/api/v1/links")).orElseThrow().limit()).isEqualTo(3);
        assertThat(small.select(request("GET", "/api/v1/links/x1y")).orElseThrow().limit()).isEqualTo(4);
        assertThat(small.select(request("GET", "/x1y")).orElseThrow().limit()).isEqualTo(5);
    }
}
