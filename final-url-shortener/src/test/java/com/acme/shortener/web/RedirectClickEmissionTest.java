package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.acme.shortener.domain.ClickEvent;
import com.acme.shortener.domain.RedirectTarget;
import com.acme.shortener.error.ErrorEnvelopeWriter;
import com.acme.shortener.error.LinkExpiredException;
import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.service.ClickDimensionExtractor;
import com.acme.shortener.service.ClickEventPublisher;
import com.acme.shortener.service.CountryResolver;
import com.acme.shortener.service.RedirectCache;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import com.acme.shortener.service.ReferrerHostExtractor;
import com.acme.shortener.service.UserAgentClassifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** REQ-7, REQ-12: only a successful GET 302 offers a click event; HEAD, 404, 410 and 429 emit nothing. */
class RedirectClickEmissionTest {

    private static final String IP = "203.0.113.7";
    private static final String MOBILE_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1";

    private final RedirectCache cache = mock(RedirectCache.class);
    private final ClickEventPublisher publisher = mock(ClickEventPublisher.class);
    private final ClickDimensionExtractor extractor = new ClickDimensionExtractor(new UserAgentClassifier(),
            new ReferrerHostExtractor(), new CountryResolver((Path) null), "unit-test-secret");
    private final RedirectController controller =
            new RedirectController(cache, new SimpleMeterRegistry(), publisher, extractor);

    private static MockHttpServletRequest request(String method, String code) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/" + code);
        request.setRemoteAddr(IP);
        request.addHeader(HttpHeaders.USER_AGENT, MOBILE_UA);
        request.addHeader(HttpHeaders.REFERER, "https://news.site.com/a?b=c");
        return request;
    }

    @Test
    void successfulGetRedirectEmitsOneCoarseClickEvent() {
        when(cache.resolve("abc1234")).thenReturn(Optional.of(new RedirectTarget("https://example.com/x", null)));
        Instant before = Instant.now();

        ResponseEntity<Void> response = controller.redirect("abc1234", request("GET", "abc1234"));

        assertThat(response.getStatusCode().value()).isEqualTo(302);
        ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(publisher).offer(captor.capture());
        ClickEvent event = captor.getValue();
        assertThat(event.code()).isEqualTo("abc1234");
        assertThat(event.eventId()).isNotNull();
        assertThat(event.occurredAt()).isBetween(before, Instant.now());
        assertThat(event.dimensions().referrerDomain()).isEqualTo("news.site.com");
        assertThat(event.dimensions().deviceClass()).isEqualTo("mobile");
        assertThat(event.dimensions().browserClass()).isEqualTo("safari");
        assertThat(event.dimensions().country()).isEqualTo("unknown");
        assertThat(event.visitorHash()).matches("^[0-9a-f]{64}$");
        assertThat(event.toString()).doesNotContain(IP).doesNotContain("iPhone").doesNotContain("?b=c");
    }

    @Test
    void headRedirectEmitsNothing() {
        when(cache.resolve("abc1234")).thenReturn(Optional.of(new RedirectTarget("https://example.com/x", null)));

        ResponseEntity<Void> response = controller.redirect("abc1234", request("HEAD", "abc1234"));

        assertThat(response.getStatusCode().value()).isEqualTo(302);
        verify(publisher, never()).offer(any());
    }

    @Test
    void notFoundEmitsNothing() {
        when(cache.resolve("missing1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> controller.redirect("missing1", request("GET", "missing1")))
                .isInstanceOf(LinkNotFoundException.class);
        verify(publisher, never()).offer(any());
    }

    @Test
    void expiredEmitsNothing() {
        when(cache.resolve("old1234")).thenReturn(
                Optional.of(new RedirectTarget("https://example.com/x", Instant.now().minusSeconds(1))));

        assertThatThrownBy(() -> controller.redirect("old1234", request("GET", "old1234")))
                .isInstanceOf(LinkExpiredException.class);
        assertThatThrownBy(() -> controller.redirect("old1234", request("HEAD", "old1234")))
                .isInstanceOf(LinkExpiredException.class);
        verify(publisher, never()).offer(any());
    }

    @Test
    void rateLimitedRedirectReturns429AndEmitsNothing() throws Exception {
        when(cache.resolve("abc1234")).thenReturn(Optional.of(new RedirectTarget("https://example.com/x", null)));
        RedisRateLimiter limiter = mock(RedisRateLimiter.class);
        when(limiter.check(eq("redirect"), anyString(), anyInt())).thenReturn(new Decision(false, 301, 12));
        RateLimitFilter filter = new RateLimitFilter(limiter, RateLimitFilterTest.properties(60, 600, 300),
                new ErrorEnvelopeWriter(), new SimpleMeterRegistry());
        AtomicInteger controllerCalls = new AtomicInteger();
        FilterChain toController = (req, res) -> {
            controllerCalls.incrementAndGet();
            controller.redirect("abc1234", (HttpServletRequest) req);
        };
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("GET", "abc1234"), response, toController);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("12");
        assertThat(response.getHeader(HttpHeaders.LOCATION)).isNull();
        assertThat(controllerCalls).hasValue(0);
        verify(publisher, never()).offer(any());
    }

    @Test
    void publisherFailureNeverFailsTheRedirect() {
        when(cache.resolve("abc1234")).thenReturn(Optional.of(new RedirectTarget("https://example.com/x", null)));
        when(publisher.offer(any())).thenThrow(new IllegalStateException("boom"));

        ResponseEntity<Void> response = controller.redirect("abc1234", request("GET", "abc1234"));

        assertThat(response.getStatusCode().value()).isEqualTo(302);
        assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION)).isEqualTo("https://example.com/x");
    }
}
