package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.repository.ApiKeyRepository;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.AccountService.PasswordPolicyViolationException;
import com.acme.shortener.service.AccountService.RedeemResult;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import com.acme.shortener.service.SetPasswordLinkChecker;
import com.acme.shortener.web.PageLayout.Csrf;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Change-password (signed in) and set-password (public, operator-issued link) pages.
 *
 * <p>Change password: each submission first reserves a place in the per-account failure counter (the same
 * {@code login-account} counter as sign-in, keyed by the e-mail HMAC), so wrong current passwords count
 * towards the sign-in limit; a success or a failure that is not a wrong current password refunds it. On
 * success the session epoch is bumped (all other sessions die), the current session is deleted and a rotated
 * one with the new epoch is issued. Passwords are never echoed, logged or put in a URL.
 *
 * <p>Set password: the token is only in the query of the first GET, then in a hidden field. Invalid tokens are
 * rejected on a cheap hash lookup before any bcrypt work; every non-valid case renders the same generic page.
 */
@Hidden
@Controller
@RequestMapping(SecurityConfig.WEB_PATH)
public class WebPasswordController {

    static final String CURRENT_ERROR = "The current password is incorrect";
    static final String MISMATCH_ERROR = "The passwords do not match";
    static final String EMAIL_REQUIRED_ERROR = "Enter your e-mail address";
    static final String EMAIL_MISMATCH_ERROR = "This e-mail address does not match the account";
    static final String EMAIL_TAKEN_ERROR = "This e-mail address already belongs to another account";
    static final URI AFTER_CHANGE = URI.create("/app/password?changed");
    static final URI LOGIN = URI.create(SecurityConfig.LOGIN_PATH);

    private static final Logger log = LoggerFactory.getLogger(WebPasswordController.class);

    private final AccountService accountService;
    private final ApiKeyRepository accounts;
    private final SetPasswordLinkChecker linkChecker;
    private final WebSessionRepository sessions;
    private final RedisRateLimiter rateLimiter;
    private final CsrfTokenRepository csrfTokenRepository;
    private final int accountLimit;
    private final long windowSeconds;
    private final boolean cookieSecure;

    public WebPasswordController(AccountService accountService, ApiKeyRepository accounts,
            SetPasswordLinkChecker linkChecker, WebSessionRepository sessions, RedisRateLimiter rateLimiter,
            CsrfTokenRepository webCsrfTokenRepository, ShortenerProperties properties) {
        this.accountService = accountService;
        this.accounts = accounts;
        this.linkChecker = linkChecker;
        this.sessions = sessions;
        this.rateLimiter = rateLimiter;
        this.csrfTokenRepository = webCsrfTokenRepository;
        this.accountLimit = properties.auth().accountFailureLimit();
        this.windowSeconds = properties.auth().failureWindow().toSeconds();
        this.cookieSecure = properties.web().cookieSecure();
    }

    @GetMapping("/password")
    public ResponseEntity<String> changeForm(CsrfToken csrfToken, HttpServletRequest request) {
        boolean changed = request.getParameterMap().containsKey("changed");
        return WebResponses.page(HttpStatus.OK,
                PasswordPages.changePasswordForm(Csrf.of(csrfToken), changed, Map.of()));
    }

    @PostMapping("/password")
    public ResponseEntity<String> change(@AuthenticationPrincipal ApiKeyPrincipal principal,
            @RequestParam(name = "current", required = false) String current,
            @RequestParam(name = "newPassword", required = false) String newPassword,
            @RequestParam(name = "confirm", required = false) String confirm,
            CsrfToken csrfToken, HttpServletRequest request, HttpServletResponse response) {
        Csrf csrf = Csrf.of(csrfToken);
        String newValue = newPassword == null ? "" : newPassword;
        String accountKey = accounts.findEmailHash(principal.id()).orElse("account-" + principal.id());

        Decision reservation = rateLimiter.check(WebLoginController.ACCOUNT_BUCKET, accountKey, accountLimit,
                windowSeconds);
        if (!reservation.allowed()) {
            log.info("Password change rate limited for account id={}", principal.id());
            return WebResponses.tooManyRequests(reservation.retryAfterSeconds());
        }

        if (!newValue.equals(confirm == null ? "" : confirm)) {
            refund(accountKey);
            return WebResponses.page(HttpStatus.BAD_REQUEST,
                    PasswordPages.changePasswordForm(csrf, false, Map.of("confirm", MISMATCH_ERROR)));
        }

        Optional<Long> epoch;
        try {
            epoch = accountService.changePassword(principal.id(), current, newValue);
        } catch (PasswordPolicyViolationException ex) {
            // The current password was right, so this is not a credential failure.
            refund(accountKey);
            return WebResponses.page(HttpStatus.BAD_REQUEST, PasswordPages.changePasswordForm(csrf, false,
                    Map.of("newPassword", String.join(" ", ex.getViolations()))));
        }
        if (epoch.isEmpty()) {
            // The reservation stays: a wrong current password counts as a failure.
            return WebResponses.page(HttpStatus.BAD_REQUEST,
                    PasswordPages.changePasswordForm(csrf, false, Map.of("current", CURRENT_ERROR)));
        }

        refund(accountKey);
        WebSessionRepository.sessionId(request).ifPresent(sessions::delete);
        String sessionId = sessions.create(principal.id(), epoch.get());
        response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie(sessionId).toString());
        csrfTokenRepository.saveToken(null, request, response);
        log.info("Password changed and session rotated for account id={}", principal.id());
        return ResponseEntity.status(HttpStatus.FOUND).location(AFTER_CHANGE).build();
    }

    @GetMapping("/set-password")
    public ResponseEntity<String> setPasswordForm(@RequestParam(name = "token", required = false) String token,
            CsrfToken csrfToken) {
        if (!linkChecker.isValid(token)) {
            return noStore(WebResponses.page(HttpStatus.BAD_REQUEST, PasswordPages.invalidLink()));
        }
        return noStore(WebResponses.page(HttpStatus.OK,
                PasswordPages.setPasswordForm(Csrf.of(csrfToken), token, "", Map.of())));
    }

    @PostMapping("/set-password")
    public ResponseEntity<String> setPassword(@RequestParam(name = "token", required = false) String token,
            @RequestParam(name = "email", required = false) String email,
            @RequestParam(name = "password", required = false) String password,
            @RequestParam(name = "confirm", required = false) String confirm,
            CsrfToken csrfToken) {
        Csrf csrf = Csrf.of(csrfToken);
        if (!linkChecker.isValid(token)) {
            return noStore(WebResponses.page(HttpStatus.BAD_REQUEST, PasswordPages.invalidLink()));
        }
        String typedEmail = email == null ? "" : email;
        String newValue = password == null ? "" : password;
        if (typedEmail.isBlank()) {
            return form(HttpStatus.BAD_REQUEST, csrf, token, typedEmail, Map.of("email", EMAIL_REQUIRED_ERROR));
        }
        if (!newValue.equals(confirm == null ? "" : confirm)) {
            return form(HttpStatus.BAD_REQUEST, csrf, token, typedEmail, Map.of("confirm", MISMATCH_ERROR));
        }

        RedeemResult result = accountService.redeem(token, typedEmail, newValue);
        return switch (result.status()) {
            case REDEEMED -> noStore(ResponseEntity.status(HttpStatus.FOUND).location(LOGIN).build());
            case POLICY_VIOLATION -> form(HttpStatus.BAD_REQUEST, csrf, token, typedEmail,
                    Map.of("password", String.join(" ", result.violations())));
            case EMAIL_MISMATCH -> form(HttpStatus.BAD_REQUEST, csrf, token, typedEmail,
                    Map.of("email", EMAIL_MISMATCH_ERROR));
            case EMAIL_TAKEN -> form(HttpStatus.CONFLICT, csrf, token, typedEmail,
                    Map.of("email", EMAIL_TAKEN_ERROR));
            case INVALID_LINK -> noStore(WebResponses.page(HttpStatus.BAD_REQUEST, PasswordPages.invalidLink()));
        };
    }

    private ResponseEntity<String> form(HttpStatus status, Csrf csrf, String token, String email,
            Map<String, String> errors) {
        return noStore(WebResponses.page(status, PasswordPages.setPasswordForm(csrf, token, email, errors)));
    }

    private static <T> ResponseEntity<T> noStore(ResponseEntity<T> response) {
        return ResponseEntity.status(response.getStatusCode())
                .headers(response.getHeaders())
                .cacheControl(CacheControl.noStore())
                .body(response.getBody());
    }

    private void refund(String accountKey) {
        rateLimiter.refund(WebLoginController.ACCOUNT_BUCKET, accountKey, windowSeconds);
    }

    private ResponseCookie sessionCookie(String value) {
        return ResponseCookie.from(WebSessionRepository.COOKIE_NAME, value)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path(SecurityConfig.WEB_PATH)
                .build();
    }
}
