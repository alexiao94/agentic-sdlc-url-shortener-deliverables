package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Link;
import com.acme.shortener.error.AliasReservedException;
import com.acme.shortener.error.AliasTakenException;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.service.LinkService;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import com.acme.shortener.web.LinkPages.CreateLinkValues;
import com.acme.shortener.web.PageLayout.Csrf;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * The create-link page of the web interface. Validation errors (target URL, alias pattern, an expiry that
 * is not in the future) re-render the form with HTTP 200, inline errors and the entered values. A valid
 * form is counted in the key's shared {@code write} rate-limit bucket (the same bucket as
 * {@code POST /api/v1/links}) and then created by the unchanged {@link LinkService#create}, owned by the
 * signed-in key. Taken and reserved aliases become inline errors; over the limit the 429 page is shown.
 */
@Hidden
@Controller
@RequestMapping(SecurityConfig.WEB_PATH)
public class WebLinkController {

    static final String NEW_LINK_PATH = "/links/new";

    static final String TARGET_URL_ERROR = "Enter a full web address starting with http:// or https://";
    static final String ALIAS_ERROR = "Use 3 to 32 letters, digits, '-' or '_'";
    static final String EXPIRY_FORMAT_ERROR = "Enter a valid date and time";
    static final String EXPIRY_PAST_ERROR = "The expiry must be in the future";

    private static final Logger log = LoggerFactory.getLogger(WebLinkController.class);

    private final LinkService linkService;
    private final RedisRateLimiter rateLimiter;
    private final Clock clock;
    private final int writePerMinute;
    private final String baseUrl;

    public WebLinkController(LinkService linkService, RedisRateLimiter rateLimiter, Clock clock,
            ShortenerProperties properties) {
        this.linkService = linkService;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
        this.writePerMinute = properties.rateLimit().writePerMinute();
        String base = properties.baseUrl();
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    @GetMapping(NEW_LINK_PATH)
    public ResponseEntity<String> form(CsrfToken csrfToken) {
        return WebResponses.page(HttpStatus.OK, LinkPages.createLinkForm(Csrf.of(csrfToken),
                CreateLinkValues.empty(), Map.of()));
    }

    @PostMapping(NEW_LINK_PATH)
    public ResponseEntity<String> create(@AuthenticationPrincipal ApiKeyPrincipal principal,
            @Valid @ModelAttribute("form") CreateLinkForm form, BindingResult binding, CsrfToken csrfToken,
            HttpServletRequest request) {
        Csrf csrf = Csrf.of(csrfToken);
        // The values as typed, so the form shows exactly what was entered (also when a value did not convert).
        CreateLinkValues entered = new CreateLinkValues(request.getParameter("targetUrl"),
                request.getParameter("alias"), request.getParameter("expiresAt"));

        Map<String, String> errors = fieldErrors(binding);
        Instant expiresAt = null;
        if (form != null && !errors.containsKey("expiresAt")) {
            expiresAt = form.expiresAtUtc();
            if (expiresAt != null && !expiresAt.isAfter(clock.instant())) {
                errors.put("expiresAt", EXPIRY_PAST_ERROR);
            }
        }
        if (form == null || !errors.isEmpty()) {
            return WebResponses.page(HttpStatus.OK, LinkPages.createLinkForm(csrf, entered, errors));
        }

        Decision decision = rateLimiter.check(RateLimitFilter.BUCKET_WRITE, String.valueOf(principal.id()),
                writePerMinute);
        if (!decision.allowed()) {
            log.info("Web link creation rate limited for key id={}", principal.id());
            return WebResponses.tooManyRequests(decision.retryAfterSeconds());
        }

        Link link;
        try {
            link = linkService.create(principal.id(), form.targetUrl(), form.alias(), expiresAt);
        } catch (AliasTakenException ex) {
            return WebResponses.page(HttpStatus.OK,
                    LinkPages.createLinkForm(csrf, entered, Map.of("alias", LinkPages.ALIAS_TAKEN)));
        } catch (AliasReservedException ex) {
            return WebResponses.page(HttpStatus.OK,
                    LinkPages.createLinkForm(csrf, entered, Map.of("alias", LinkPages.ALIAS_RESERVED)));
        }
        String shortUrl = baseUrl + "/" + link.code();
        return WebResponses.page(HttpStatus.OK,
                LinkPages.linkCreated(csrf, link.code(), shortUrl, link.targetUrl(), link.expiresAt()));
    }

    /** One human-readable message per field with an error. */
    private static Map<String, String> fieldErrors(BindingResult binding) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (FieldError error : binding.getFieldErrors()) {
            String message = switch (error.getField()) {
                case "targetUrl" -> TARGET_URL_ERROR;
                case "alias" -> ALIAS_ERROR;
                case "expiresAt" -> EXPIRY_FORMAT_ERROR;
                default -> null;
            };
            if (message != null) {
                errors.putIfAbsent(error.getField(), message);
            }
        }
        return errors;
    }
}
