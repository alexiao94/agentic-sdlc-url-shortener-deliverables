package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import com.acme.shortener.web.PageLayout.Csrf;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Sign-in and sign-out of the web interface with e-mail and password. Each attempt first reserves one
 * place in the per-account counter ({@code login-account}, keyed by the e-mail HMAC) and in the per-address
 * counter ({@code login-ip}, keyed by an IP HMAC); when either is exhausted the 429 page is returned before
 * any password is checked. A failed attempt keeps its reservation, a successful one gives both back, so the
 * counters count failures only. A successful sign-in deletes any session the browser carried (no fixation),
 * starts a new Redis session and sets the {@value WebSessionRepository#COOKIE_NAME} cookie (HttpOnly, Secure,
 * SameSite=Lax, Path=/app). The password is never echoed, logged or put in a URL.
 */
@Hidden
@Controller
@RequestMapping(SecurityConfig.WEB_PATH)
public class WebLoginController {

    static final String ACCOUNT_BUCKET = "login-account";
    static final String IP_BUCKET = "login-ip";
    static final String INVALID_CREDENTIALS = "Invalid e-mail or password";
    static final URI AFTER_LOGIN = URI.create("/app/links/new");
    static final URI LOGIN = URI.create(SecurityConfig.LOGIN_PATH);

    private static final Logger log = LoggerFactory.getLogger(WebLoginController.class);

    private final AccountService accountService;
    private final ApiKeyService apiKeyService;
    private final WebSessionRepository sessions;
    private final RedisRateLimiter rateLimiter;
    private final CsrfTokenRepository csrfTokenRepository;
    private final int accountLimit;
    private final int addressLimit;
    private final long windowSeconds;
    private final boolean cookieSecure;
    private final boolean registrationEnabled;
    private final ClientAddressHasher hasher;

    public WebLoginController(AccountService accountService, ApiKeyService apiKeyService,
            WebSessionRepository sessions, RedisRateLimiter rateLimiter, CsrfTokenRepository webCsrfTokenRepository,
            ShortenerProperties properties) {
        this(accountService, apiKeyService, sessions, rateLimiter, webCsrfTokenRepository, properties,
                new ClientAddressHasher(properties));
    }

    @Autowired
    public WebLoginController(AccountService accountService, ApiKeyService apiKeyService,
            WebSessionRepository sessions, RedisRateLimiter rateLimiter, CsrfTokenRepository webCsrfTokenRepository,
            ShortenerProperties properties, ClientAddressHasher hasher) {
        this.accountService = accountService;
        this.apiKeyService = apiKeyService;
        this.sessions = sessions;
        this.rateLimiter = rateLimiter;
        this.csrfTokenRepository = webCsrfTokenRepository;
        this.accountLimit = properties.auth().accountFailureLimit();
        this.addressLimit = properties.auth().addressFailureLimit();
        this.windowSeconds = properties.auth().failureWindow().toSeconds();
        this.cookieSecure = properties.web().cookieSecure();
        this.registrationEnabled = properties.registration().enabled();
        this.hasher = hasher;
    }

    @GetMapping("/login")
    public ResponseEntity<String> form(CsrfToken csrfToken) {
        return WebResponses.page(HttpStatus.OK,
                AuthPages.login(Csrf.of(csrfToken), false, registrationEnabled));
    }

    @PostMapping("/login")
    public ResponseEntity<String> signIn(@RequestParam(name = "email", required = false) String email,
            @RequestParam(name = "password", required = false) String password,
            CsrfToken csrfToken, HttpServletRequest request, HttpServletResponse response) {
        String accountId = apiKeyService.hashEmail(email == null ? "" : email);
        String addressId = hashIp(request.getRemoteAddr());

        Decision account = rateLimiter.check(ACCOUNT_BUCKET, accountId, accountLimit, windowSeconds);
        Decision address = rateLimiter.check(IP_BUCKET, addressId, addressLimit, windowSeconds);
        if (!account.allowed() || !address.allowed()) {
            long retryAfter = Math.max(account.allowed() ? 0 : account.retryAfterSeconds(),
                    address.allowed() ? 0 : address.retryAfterSeconds());
            log.info("Web sign-in rate limited");
            return WebResponses.tooManyRequests(retryAfter);
        }

        Optional<Long> verified = accountService.verify(email, password);
        if (verified.isEmpty()) {
            log.info("Web sign-in rejected");
            return WebResponses.page(HttpStatus.UNAUTHORIZED,
                    AuthPages.login(Csrf.of(csrfToken), true, registrationEnabled));
        }

        rateLimiter.refund(ACCOUNT_BUCKET, accountId, windowSeconds);
        rateLimiter.refund(IP_BUCKET, addressId, windowSeconds);
        WebSessionRepository.sessionId(request).ifPresent(sessions::delete);
        String sessionId = sessions.create(verified.get());
        response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie(sessionId, null).toString());
        // A fresh CSRF token after the privilege change.
        csrfTokenRepository.saveToken(null, request, response);
        log.info("Web sign-in succeeded for account id={}", verified.get());
        return ResponseEntity.status(HttpStatus.FOUND).location(AFTER_LOGIN).build();
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> signOut(HttpServletRequest request, HttpServletResponse response) {
        WebSessionRepository.sessionId(request).ifPresent(sessions::delete);
        response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie("", Duration.ZERO).toString());
        csrfTokenRepository.saveToken(null, request, response);
        log.info("Web sign-out");
        return ResponseEntity.status(HttpStatus.FOUND).location(LOGIN).build();
    }

    private ResponseCookie sessionCookie(String value, Duration maxAge) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(WebSessionRepository.COOKIE_NAME, value)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path(SecurityConfig.WEB_PATH);
        if (maxAge != null) {
            builder.maxAge(maxAge);
        }
        return builder.build();
    }

    /** HMAC of the client IP, so the rate-limit key never contains the IP itself. */
    String hashIp(String ip) {
        return hasher.hash(ip);
    }
}
