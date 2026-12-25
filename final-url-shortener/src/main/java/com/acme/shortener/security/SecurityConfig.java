package com.acme.shortener.security;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.error.ErrorEnvelopeWriter;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.web.ClientAddressHasher;
import com.acme.shortener.web.ErrorPages;
import com.acme.shortener.web.RateLimitFilter;
import com.acme.shortener.web.WebResponses;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Two filter chains.
 * <ul>
 *   <li>{@code webSecurityFilterChain} (order 1, {@code /app/**} only): the browser interface. The security
 *       context comes from the Redis-backed {@link WebSessionRepository} (no HttpSession is ever created),
 *       CSRF is enforced with an HttpOnly cookie token posted in a hidden {@code _csrf} field, unauthenticated
 *       pages redirect to {@code /app/login}, and access-denied or CSRF failures render a 403 page. The
 *       homepage ({@code GET}/{@code HEAD} of exactly {@code /app} and {@code /app/}), sign-in,
 *       self-registration, the set-password page and the assets are public. Every response carries the CSP,
 *       frame, nosniff, referrer and no-store headers.</li>
 *   <li>{@code securityFilterChain} (everything else, unchanged): stateless; the management API under
 *       /api/** requires an API key; key administration and Prometheus require the OPERATOR role; probes,
 *       API docs and the public redirect are open. 401/403 are written in the standard error envelope. The
 *       rate limit filter runs right after API key authentication and before authorization and the
 *       controllers. This chain never reads the web session cookie.</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
@SecurityScheme(name = SecurityConfig.BEARER_SCHEME, type = SecuritySchemeType.HTTP, scheme = "bearer",
        description = "API key sent as 'Authorization: Bearer <key>'")
@SecurityScheme(name = SecurityConfig.API_KEY_SCHEME, type = SecuritySchemeType.APIKEY,
        in = SecuritySchemeIn.HEADER, paramName = ApiKeyAuthenticationFilter.API_KEY_HEADER,
        description = "API key sent as 'X-API-Key: <key>'")
public class SecurityConfig {

    public static final String BEARER_SCHEME = "bearerAuth";
    public static final String API_KEY_SCHEME = "apiKeyHeader";

    /** The web interface's Content-Security-Policy, exactly as in the design and conventions. */
    public static final String WEB_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; "
            + "form-action 'self'";

    public static final String WEB_PATH = "/app";
    public static final String LOGIN_PATH = "/app/login";
    public static final String SET_PASSWORD_PATH = "/app/set-password";

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /**
     * Nobody signs in through Spring Security's username and password support (the web sign-in is checked by
     * the application itself), so no user exists. Defining this bean makes Spring Boot's default-user
     * auto-configuration back off: no generated password is created or logged.
     */
    @Bean
    UserDetailsService noUserDetailsService() {
        return username -> {
            throw new UsernameNotFoundException("Password sign-in is not supported");
        };
    }

    /** CSRF tokens of the web interface in an HttpOnly, SameSite=Lax cookie scoped to /app. */
    @Bean
    CookieCsrfTokenRepository webCsrfTokenRepository(ShortenerProperties properties) {
        CookieCsrfTokenRepository repository = new CookieCsrfTokenRepository();
        repository.setCookiePath(WEB_PATH);
        boolean secure = properties.web().cookieSecure();
        repository.setCookieCustomizer(cookie -> cookie
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .path(WEB_PATH));
        return repository;
    }

    @Bean
    @Order(1)
    SecurityFilterChain webSecurityFilterChain(HttpSecurity http, WebSessionRepository webSessionRepository,
            CookieCsrfTokenRepository webCsrfTokenRepository) throws Exception {
        http
                .securityMatcher(WEB_PATH + "/**")
                .csrf(csrf -> csrf.csrfTokenRepository(webCsrfTokenRepository))
                .securityContext(context -> context.securityContextRepository(webSessionRepository))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.NEVER))
                .requestCache(cache -> cache.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                .addFilterAfter(new WebStoreFailureFilter(), HeaderWriterFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(LOGIN_PATH, WEB_PATH + "/register", SET_PASSWORD_PATH,
                                WEB_PATH + "/assets/**").permitAll()
                        .requestMatchers(HttpMethod.GET, WEB_PATH, WEB_PATH + "/").permitAll()
                        .requestMatchers(HttpMethod.HEAD, WEB_PATH, WEB_PATH + "/").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, ex) ->
                                response.sendRedirect(request.getContextPath() + LOGIN_PATH))
                        .accessDeniedHandler((request, response, ex) ->
                                WebResponses.write(response, HttpStatus.FORBIDDEN.value(), ErrorPages.forbidden())))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(WEB_CSP))
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(contentType -> { })
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                        .cacheControl(cache -> { }));
        return http.build();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ErrorEnvelopeWriter envelopeWriter,
            ApiKeyService apiKeyService, RedisRateLimiter rateLimiter, ShortenerProperties properties,
            MeterRegistry meterRegistry, ClientAddressHasher clientAddressHasher) throws Exception {
        // Created here rather than as beans, so they are not also registered as plain servlet filters.
        ApiKeyAuthenticationFilter apiKeyFilter = new ApiKeyAuthenticationFilter(apiKeyService, envelopeWriter);
        RateLimitFilter rateLimitFilter = new RateLimitFilter(rateLimiter, properties, envelopeWriter, meterRegistry,
                clientAddressHasher);
        http
                .csrf(csrf -> csrf.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(apiKeyFilter, AnonymousAuthenticationFilter.class)
                .addFilterAfter(rateLimitFilter, ApiKeyAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/keys", "/api/v1/keys/**").hasRole("OPERATOR")
                        .requestMatchers("/api/**").authenticated()
                        .requestMatchers("/actuator/prometheus").hasRole("OPERATOR")
                        .requestMatchers("/healthz", "/readyz", "/actuator/health/**").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/").permitAll()
                        .requestMatchers(HttpMethod.GET, "/{code}").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/{code}").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, ex) -> envelopeWriter.write(
                                response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                                "A valid API key is required"))
                        .accessDeniedHandler((request, response, ex) -> envelopeWriter.write(
                                response, HttpStatus.FORBIDDEN, "FORBIDDEN",
                                "Access denied")));
        return http.build();
    }

    /**
     * Turns a session-store (Redis) failure raised inside the web chain, e.g. while loading the session to
     * authorize a page, into the 503 page instead of a generic error. Logged by exception type only.
     */
    static final class WebStoreFailureFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            try {
                chain.doFilter(request, response);
            } catch (RuntimeException | ServletException ex) {
                DataAccessException storeFailure = findDataAccess(ex);
                if (storeFailure == null || response.isCommitted()) {
                    throw ex;
                }
                log.warn("Web request failed: session store unavailable ({})",
                        storeFailure.getClass().getSimpleName());
                response.resetBuffer();
                WebResponses.write(response, HttpStatus.SERVICE_UNAVAILABLE.value(), ErrorPages.unavailable());
            }
        }

        private static DataAccessException findDataAccess(Throwable ex) {
            for (Throwable t = ex; t != null; t = t.getCause()) {
                if (t instanceof DataAccessException dataAccess) {
                    return dataAccess;
                }
                if (t.getCause() == t) {
                    break;
                }
            }
            return null;
        }
    }
}
