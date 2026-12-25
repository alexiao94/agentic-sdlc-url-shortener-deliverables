package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.service.AnalyticsService;
import com.acme.shortener.service.LinkService;
import com.acme.shortener.web.PageLayout.Csrf;
import io.swagger.v3.oas.annotations.Hidden;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Read-only analytics page of one of the signed-in key's links. The data comes from the unchanged
 * {@link AnalyticsService#analytics}, so it is identical to {@code GET /api/v1/links/{code}/analytics} and
 * subject to the same ownership rule: another owner's link (also for an OPERATOR), a deleted or an unknown
 * link gives the 404 'Link not found' page (see {@link WebExceptionHandler}); an invalid range gives 400.
 * The page has no form other than the layout's sign-out.
 */
@Hidden
@Controller
@RequestMapping(SecurityConfig.WEB_PATH)
public class WebAnalyticsController {

    private final AnalyticsService analyticsService;
    private final LinkService linkService;
    private final String baseUrl;

    public WebAnalyticsController(AnalyticsService analyticsService, LinkService linkService,
            ShortenerProperties properties) {
        this.analyticsService = analyticsService;
        this.linkService = linkService;
        String base = properties.baseUrl();
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    @GetMapping("/links/{code}/analytics")
    public ResponseEntity<String> analytics(@AuthenticationPrincipal ApiKeyPrincipal principal,
            @PathVariable String code,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            CsrfToken csrfToken) {
        // Ownership and range are enforced by the service; it throws before anything is rendered.
        AnalyticsResponse analytics = analyticsService.analytics(code, principal.id(), from, to);
        String targetUrl = linkService.get(code, principal.id()).link().targetUrl();
        String html = AnalyticsPage.analytics(Csrf.of(csrfToken), code, baseUrl + "/" + code, targetUrl,
                analytics);
        return WebResponses.page(HttpStatus.OK, html);
    }
}
