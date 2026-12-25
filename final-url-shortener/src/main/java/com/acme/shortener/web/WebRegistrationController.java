package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.error.EmailAlreadyRegisteredException;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.AccountService.PasswordPolicyViolationException;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import com.acme.shortener.web.AuthPages.RegisterValues;
import com.acme.shortener.web.PageLayout.Csrf;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Public self-registration of the web interface with e-mail and password. Success redirects to the sign-in
 * page; no API key is created or shown. Every submission is counted in the per-client-IP hourly
 * {@code register} bucket before validation. The password is never echoed and never logged; logs carry only
 * the account id or the rejection reason.
 */
@Hidden
@Controller
@RequestMapping(SecurityConfig.WEB_PATH)
public class WebRegistrationController {

    static final String BUCKET = "register";
    static final String EMAIL_ERROR = "Enter a valid email address";
    static final URI AFTER_REGISTER = URI.create(SecurityConfig.LOGIN_PATH);

    private static final Logger log = LoggerFactory.getLogger(WebRegistrationController.class);

    private final AccountService accountService;
    private final RedisRateLimiter rateLimiter;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final int limitPerHour;
    private final ClientAddressHasher hasher;

    public WebRegistrationController(AccountService accountService, RedisRateLimiter rateLimiter,
            MeterRegistry meterRegistry, ShortenerProperties properties, ClientAddressHasher hasher) {
        this.accountService = accountService;
        this.rateLimiter = rateLimiter;
        this.meterRegistry = meterRegistry;
        this.enabled = properties.registration().enabled();
        this.limitPerHour = properties.registration().rateLimitPerHour();
        this.hasher = hasher;
    }

    @GetMapping("/register")
    public ResponseEntity<String> form(CsrfToken csrfToken) {
        if (!enabled) {
            return disabled();
        }
        return WebResponses.page(HttpStatus.OK, AuthPages.registerForm(Csrf.of(csrfToken),
                RegisterValues.empty(), Map.of()));
    }

    @PostMapping("/register")
    public ResponseEntity<String> register(@Valid @ModelAttribute("form") RegistrationForm form,
            BindingResult binding, CsrfToken csrfToken, HttpServletRequest request) {
        if (!enabled) {
            return disabled();
        }
        Csrf csrf = Csrf.of(csrfToken);

        Decision decision = rateLimiter.check(BUCKET, hasher.hash(request.getRemoteAddr()), limitPerHour, 3600);
        if (!decision.allowed()) {
            return rejected("rate_limited", WebResponses.tooManyRequests(decision.retryAfterSeconds()));
        }

        // Only the e-mail is re-rendered; the password is never sent back.
        RegisterValues entered = new RegisterValues(request.getParameter("email"));
        Map<String, String> errors = new LinkedHashMap<>();
        for (FieldError error : binding.getFieldErrors()) {
            if ("email".equals(error.getField())) {
                errors.putIfAbsent("email", EMAIL_ERROR);
            }
        }
        if (form == null || !errors.isEmpty()) {
            return rejected("invalid", WebResponses.page(HttpStatus.BAD_REQUEST,
                    AuthPages.registerForm(csrf, entered, errors)));
        }

        ApiKey account;
        try {
            account = accountService.register(form.email(), form.password());
        } catch (PasswordPolicyViolationException ex) {
            return rejected("policy", WebResponses.page(HttpStatus.BAD_REQUEST, AuthPages.registerForm(csrf, entered,
                    Map.of("password", String.join(" ", ex.getViolations())))));
        } catch (EmailAlreadyRegisteredException ex) {
            return rejected("duplicate", WebResponses.page(HttpStatus.CONFLICT,
                    AuthPages.registerForm(csrf, entered, Map.of("email", ex.getMessage()))));
        }
        meterRegistry.counter("registration.created").increment();
        log.info("Registration succeeded for account id={}", account.id());
        return ResponseEntity.status(HttpStatus.FOUND).location(AFTER_REGISTER).build();
    }

    private ResponseEntity<String> disabled() {
        return WebResponses.page(HttpStatus.NOT_FOUND, ErrorPages.notFound(null));
    }

    private ResponseEntity<String> rejected(String reason, ResponseEntity<String> response) {
        meterRegistry.counter("registration.rejected", "reason", reason).increment();
        log.info("Registration rejected: {}", reason);
        return response;
    }
}
