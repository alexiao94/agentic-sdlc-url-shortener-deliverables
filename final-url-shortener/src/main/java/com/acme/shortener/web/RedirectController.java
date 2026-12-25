package com.acme.shortener.web;

import com.acme.shortener.domain.ClickDimensions;
import com.acme.shortener.domain.ClickEvent;
import com.acme.shortener.domain.RedirectTarget;
import com.acme.shortener.error.ErrorEnvelope;
import com.acme.shortener.error.LinkExpiredException;
import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.service.ClickDimensionExtractor;
import com.acme.shortener.service.ClickEventPublisher;
import com.acme.shortener.service.RedirectCache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public redirect. 302 with {@code Cache-Control: no-store} for active links, 404 for unknown or deleted
 * ones and 410 (without Location) once {@code now >= expiresAt}; HEAD answers like GET. Only a successful
 * GET 302 emits a click event, through a non-blocking offer to {@link ClickEventPublisher}.
 */
@RestController
@Tag(name = "Redirect", description = "Public short link redirect")
public class RedirectController {

    static final String TIMER_NAME = "redirect.latency";

    private static final Logger log = LoggerFactory.getLogger(RedirectController.class);

    private final RedirectCache redirectCache;
    private final MeterRegistry meterRegistry;
    private final ClickEventPublisher clickEventPublisher;
    private final ClickDimensionExtractor dimensionExtractor;

    public RedirectController(RedirectCache redirectCache, MeterRegistry meterRegistry,
            ClickEventPublisher clickEventPublisher, ClickDimensionExtractor dimensionExtractor) {
        this.redirectCache = redirectCache;
        this.meterRegistry = meterRegistry;
        this.clickEventPublisher = clickEventPublisher;
        this.dimensionExtractor = dimensionExtractor;
    }

    @RequestMapping(path = "/{code:[A-Za-z0-9_-]{3,32}}", method = {RequestMethod.GET, RequestMethod.HEAD})
    @Operation(summary = "Follow a short link",
            description = "Redirects to the link's target with 302 and records a click asynchronously. "
                    + "HEAD returns the same status and headers and records no click.")
    @ApiResponse(responseCode = "302", description = "Redirect to the target URL",
            headers = @Header(name = HttpHeaders.LOCATION, description = "The target URL"))
    @ApiResponse(responseCode = "404", description = "LINK_NOT_FOUND: unknown or deleted link",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "410", description = "LINK_EXPIRED: the link's expiry time has passed",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public ResponseEntity<Void> redirect(@Parameter(description = "Short code or alias") @PathVariable String code,
            HttpServletRequest request) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "error";
        try {
            Instant now = Instant.now();
            RedirectTarget target = redirectCache.resolve(code).orElse(null);
            if (target == null) {
                outcome = "not_found";
                throw new LinkNotFoundException();
            }
            if (target.isExpiredAt(now)) {
                outcome = "expired";
                throw new LinkExpiredException();
            }
            outcome = "redirect";
            if (HttpMethod.GET.matches(request.getMethod())) {
                emitClick(code, request, now);
            }
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, target.targetUrl())
                    .cacheControl(CacheControl.noStore())
                    .build();
        } finally {
            sample.stop(Timer.builder(TIMER_NAME)
                    .description("Server-side latency of public redirects")
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .register(meterRegistry));
        }
    }

    /** Never fails or blocks the redirect: analytics is best effort. Raw request data stays in this method. */
    private void emitClick(String code, HttpServletRequest request, Instant now) {
        try {
            ClickDimensions dimensions = dimensionExtractor.extract(request.getRemoteAddr(),
                    request.getHeader(HttpHeaders.USER_AGENT), request.getHeader(HttpHeaders.REFERER), now);
            clickEventPublisher.offer(ClickEvent.of(code, null, now, dimensions));
        } catch (RuntimeException ex) {
            log.warn("Recording a click failed ({})", ex.getClass().getSimpleName());
        }
    }
}
