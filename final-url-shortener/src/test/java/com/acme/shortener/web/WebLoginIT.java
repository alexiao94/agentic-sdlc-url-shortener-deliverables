package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.MutableClock;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.test.web.support.WebTestUtils;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

/**
 * REQ-4, REQ-5, REQ-6, REQ-14: sign-in with e-mail and password: success, wrong password, unknown account,
 * legacy account, the per-account and per-address limits, the window expiry (MutableClock) and equal responses.
 */
@Import(WebLoginIT.ClockTestConfiguration.class)
class WebLoginIT extends AbstractIntegrationTest {

    /** Generated per run: long, unique and not in the common-password list. */
    static final String VALID = "Pw-" + UUID.randomUUID();
    static final String OTHER = "Other-" + UUID.randomUUID();
    private static final Pattern CSRF_FIELD = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
    private static final Instant START = Instant.parse("2031-04-01T10:00:00Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(START);
        }
    }

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    AccountService accountService;

    @Autowired
    WebSessionRepository sessions;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    CookieCsrfTokenRepository webCsrfTokenRepository;

    @Autowired
    MutableClock clock;

    @BeforeEach
    void pinClock() {
        clock.set(START);
    }

    static Optional<String> setCookie(MockHttpServletResponse response, String name) {
        return response.getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(h -> h.startsWith(name + "="))
                .findFirst();
    }

    static String cookieValue(String setCookieHeader) {
        String pair = setCookieHeader.split(";", 2)[0];
        return pair.substring(pair.indexOf('=') + 1);
    }

    /** Asserts the cookie attributes case-insensitively, one by one, naming the missing one. */
    static void assertCookieAttributes(String setCookieHeader, String... attributes) {
        String lower = setCookieHeader.toLowerCase();
        for (String attribute : attributes) {
            assertThat(lower).as("Set-Cookie attribute %s in [%s]", attribute, setCookieHeader)
                    .contains(attribute.toLowerCase());
        }
    }

    static String redisKey(String sessionId) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sessionId.getBytes(StandardCharsets.UTF_8));
        return "websession:" + HexFormat.of().formatHex(digest);
    }

    static String randomIp() {
        return "10.77." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(1, 255);
    }

    static String uniqueEmail() {
        return "login." + UUID.randomUUID() + "@example.com";
    }

    /** Removes the per-request CSRF token so two pages can be compared. */
    static String normalised(String html) {
        return CSRF_FIELD.matcher(html).replaceAll("name=\"_csrf\" value=\"X\"");
    }

    /**
     * spring-security-test's {@code csrf()} permanently replaces the CSRF repository of the matching chain
     * with an HttpSession-based test repository. Tests that exercise the real cookie flow put the
     * application's repository back first, so they do not depend on test order.
     */
    private void useApplicationCsrfRepository() {
        MockHttpServletRequest request = new MockHttpServletRequest(context.getServletContext(), "GET", "/app/login");
        WebTestUtils.setCsrfTokenRepository(request, webCsrfTokenRepository);
    }

    private MockHttpServletResponse postLogin(String email, String secret, String ip, Cookie... cookies)
            throws Exception {
        var request = post("/app/login").with(csrf())
                .with(r -> {
                    r.setRemoteAddr(ip);
                    return r;
                })
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("email", email)
                .param("password", secret);
        if (cookies.length > 0) {
            request.cookie(cookies);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse postLogin(String email, String secret) throws Exception {
        return postLogin(email, secret, randomIp());
    }

    private String newAccount() {
        String email = uniqueEmail();
        accountService.register(email, VALID);
        return email;
    }

    private String signIn(String email) throws Exception {
        MockHttpServletResponse response = postLogin(email, VALID);
        assertThat(response.getStatus()).isEqualTo(302);
        return cookieValue(setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow());
    }

    @Test
    void loginFormHasLabelledEmailAndPasswordFieldsAndNoApiKeyField() throws Exception {
        useApplicationCsrfRepository();
        MockHttpServletResponse response = mockMvc.perform(get("/app/login"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        String html = response.getContentAsString();

        assertThat(response.getContentType()).startsWith("text/html");
        assertThat(html).contains("<html lang=\"en\">")
                .contains("<main id=\"main\"")
                .contains("<form method=\"post\" action=\"/app/login\"")
                .contains("<label for=\"email\">E-mail address</label>")
                .contains("<input id=\"email\" name=\"email\" type=\"email\"")
                .contains("<label for=\"password\">Password</label>")
                .contains("<input id=\"password\" name=\"password\" type=\"password\"")
                .contains("<button type=\"submit\">Sign in</button>")
                .containsPattern(CSRF_FIELD.pattern())
                .doesNotContain("Invalid e-mail or password")
                .doesNotContainIgnoringCase("api key")
                .doesNotContainIgnoringCase("apiKey");
        Cookie csrfCookie = response.getCookie("XSRF-TOKEN");
        assertThat(csrfCookie).isNotNull();
        assertThat(csrfCookie.isHttpOnly()).isTrue();
        assertThat(csrfCookie.getSecure()).isTrue();
        assertThat(csrfCookie.getPath()).isEqualTo("/app");
        assertThat(csrfCookie.getAttribute("SameSite")).isEqualToIgnoringCase("Lax");
        assertThat(setCookie(response, WebSessionRepository.COOKIE_NAME)).isEmpty();
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).noneMatch(h -> h.startsWith("JSESSIONID"));
    }

    @Test
    void signInWithTheFormsCsrfTokenRotatesTheSessionAndSetsSecureCookie() throws Exception {
        useApplicationCsrfRepository();
        String email = newAccount();
        long accountId = accountService.verify(email, VALID).orElseThrow();
        // A session the browser already carries (e.g. planted by an attacker) must not survive sign-in.
        String preLogin = sessions.create(accountId);
        assertThat(redis.hasKey(redisKey(preLogin))).isTrue();

        MockHttpServletResponse form = mockMvc.perform(get("/app/login")).andReturn().getResponse();
        Matcher matcher = CSRF_FIELD.matcher(form.getContentAsString());
        assertThat(matcher.find()).isTrue();
        String formToken = matcher.group(1);
        String csrfCookie = cookieValue(setCookie(form, "XSRF-TOKEN").orElseThrow());

        MockHttpServletResponse response = mockMvc.perform(post("/app/login")
                        .with(r -> {
                            r.setRemoteAddr(randomIp());
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email.toUpperCase())
                        .param("password", VALID)
                        .param("_csrf", formToken)
                        .cookie(new Cookie("XSRF-TOKEN", csrfCookie),
                                new Cookie(WebSessionRepository.COOKIE_NAME, preLogin)))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/links/new"))
                .andReturn().getResponse();

        String sessionCookie = setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow();
        assertCookieAttributes(sessionCookie, "HttpOnly", "Secure", "SameSite=Lax", "Path=/app");
        assertThat(sessionCookie).doesNotContain("Max-Age=0");
        String newId = cookieValue(sessionCookie);
        assertThat(newId).isNotBlank().isNotEqualTo(preLogin);
        assertThat(redis.hasKey(redisKey(newId))).isTrue();
        assertThat(redis.hasKey(redisKey(preLogin))).isFalse();
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(h -> h.startsWith("XSRF-TOKEN=") && h.contains("Max-Age=0"));
        assertThat(response.getContentAsString()).doesNotContain(VALID);

        assertThat(mockMvc.perform(get("/app/links/new")
                        .cookie(new Cookie(WebSessionRepository.COOKIE_NAME, newId)))
                .andReturn().getResponse().getRedirectedUrl()).isNotEqualTo("/app/login");
        mockMvc.perform(get("/app/links/new").cookie(new Cookie(WebSessionRepository.COOKIE_NAME, preLogin)))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
    }

    @Test
    void everySignInGivesAFreshSessionId() throws Exception {
        String email = newAccount();

        String first = signIn(email);
        String second = signIn(email);

        assertThat(first).isNotEqualTo(second);
        assertThat(first).matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    void wrongPasswordGives401WithTheGenericAlertAndNoSession() throws Exception {
        String email = newAccount();

        MockHttpServletResponse response = postLogin(email, OTHER);

        assertThat(response.getStatus()).isEqualTo(401);
        String html = response.getContentAsString();
        assertThat(html).contains("role=\"alert\">Invalid e-mail or password<")
                .contains("aria-describedby=\"password-error\"")
                .doesNotContain(OTHER)
                .doesNotContain(email);
        assertThat(setCookie(response, WebSessionRepository.COOKIE_NAME)).isEmpty();
    }

    @Test
    void unknownLegacyAndWrongPasswordGiveTheSameResponse() throws Exception {
        String known = newAccount();
        String legacy = uniqueEmail();
        apiKeyService.register(legacy, "Legacy User"); // has an API key and an e-mail, but no password

        MockHttpServletResponse wrong = postLogin(known, OTHER);
        MockHttpServletResponse unknown = postLogin(uniqueEmail(), OTHER);
        MockHttpServletResponse noPassword = postLogin(legacy, VALID);

        for (MockHttpServletResponse response : List.of(unknown, noPassword)) {
            assertThat(response.getStatus()).isEqualTo(wrong.getStatus()).isEqualTo(401);
            assertThat(response.getContentType()).isEqualTo(wrong.getContentType());
            assertThat(normalised(response.getContentAsString()))
                    .isEqualTo(normalised(wrong.getContentAsString()));
            assertThat(setCookie(response, WebSessionRepository.COOKIE_NAME)).isEmpty();
        }
    }

    @Test
    void missingFieldsAreRejectedLikeWrongCredentials() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(randomIp());
                            return r;
                        }))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("Invalid e-mail or password");
    }

    @Test
    void sixthAttemptForTheSameEmailIs429EvenFromAnotherAddressAndWithTheCorrectPassword() throws Exception {
        String email = newAccount();
        for (int i = 0; i < 5; i++) {
            assertThat(postLogin(email, OTHER + i).getStatus()).isEqualTo(401);
        }

        MockHttpServletResponse sixth = postLogin(email, VALID, randomIp());

        assertThat(sixth.getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(sixth.getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1L, 900L);
        assertThat(sixth.getContentAsString()).contains("Too many requests, try again later")
                .doesNotContainIgnoringCase("api key");
        assertThat(setCookie(sixth, WebSessionRepository.COOKIE_NAME)).isEmpty();
        // The Redis keys hold HMACs, never the e-mail.
        assertThat(redis.keys("rl:login-account:*")).isNotEmpty()
                .noneMatch(k -> k.contains(email) || k.contains("@"));
    }

    @Test
    void unknownEmailsAreLimitedLikeKnownOnes() throws Exception {
        String email = uniqueEmail();
        for (int i = 0; i < 5; i++) {
            assertThat(postLogin(email, OTHER + i).getStatus()).isEqualTo(401);
        }

        MockHttpServletResponse sixth = postLogin(email, OTHER + "6");

        assertThat(sixth.getStatus()).isEqualTo(429);
        assertThat(sixth.getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
        assertThat(sixth.getContentAsString()).doesNotContain(email);
    }

    @Test
    void twentyFailuresFromOneAddressLimitThatAddressAcrossEmails() throws Exception {
        String ip = randomIp();
        String known = newAccount();
        for (int i = 0; i < 20; i++) {
            assertThat(postLogin(uniqueEmail(), OTHER, ip).getStatus()).isEqualTo(401);
        }

        MockHttpServletResponse limited = postLogin(known, VALID, ip);

        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(limited.getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1L, 900L);
        assertThat(redis.keys("rl:login-ip:*")).isNotEmpty().noneMatch(k -> k.contains(ip));
        // Another address is unaffected.
        assertThat(postLogin(known, VALID, randomIp()).getStatus()).isEqualTo(302);
    }

    @Test
    void signInSucceedsAgainOnceTheWindowHasElapsed() throws Exception {
        String email = newAccount();
        for (int i = 0; i < 5; i++) {
            postLogin(email, OTHER + i);
        }
        assertThat(postLogin(email, VALID).getStatus()).isEqualTo(429);

        clock.advance(Duration.ofMinutes(15));

        assertThat(postLogin(email, VALID).getStatus()).isEqualTo(302);
    }

    @Test
    void aSuccessfulSignInGivesTheReservationsBack() throws Exception {
        String email = newAccount();
        for (int i = 0; i < 4; i++) {
            assertThat(postLogin(email, OTHER + i).getStatus()).isEqualTo(401);
        }
        assertThat(postLogin(email, VALID).getStatus()).isEqualTo(302); // refunded: counter stays at 4

        assertThat(postLogin(email, OTHER + "x").getStatus()).isEqualTo(401); // 5th failure, allowed
        assertThat(postLogin(email, VALID).getStatus()).isEqualTo(429); // 6th attempt
    }

    @Test
    void unauthenticatedPagesRedirectToLogin() throws Exception {
        for (String path : List.of("/app/links/new", "/app/anything", "/app/links/abc/analytics")) {
            mockMvc.perform(get(path))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("/app/login"));
        }
        // /app itself is the public entry path: it redirects to the homepage, not to sign-in.
        mockMvc.perform(get("/app"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/"));
        mockMvc.perform(get("/app/links/new").cookie(new Cookie(WebSessionRepository.COOKIE_NAME, "forged")))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
    }
}
