package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.MutableClock;
import com.acme.shortener.TestcontainersConfiguration;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * REQ-4: a signed-in browser is sent back to /app/login after 30 minutes idle, after 8 hours in
 * total despite activity, and on the next request once its account is revoked.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, WebSessionTimeoutIT.ClockTestConfiguration.class})
class WebSessionTimeoutIT {

    private static final String VALID = "Pw-" + UUID.randomUUID();

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.now());
        }
    }

    @Autowired
    WebApplicationContext context;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    AccountService accountService;

    @Autowired
    MutableClock clock;

    MockMvc mockMvc;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private ApiKey register(String name) {
        return accountService.register(name + "." + UUID.randomUUID() + "@example.com", VALID);
    }

    private MockHttpServletResponse postLogin(String email) throws Exception {
        String ip = "10.55." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(1, 255);
        return mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID))
                .andReturn().getResponse();
    }

    private Cookie signIn(String email) throws Exception {
        MockHttpServletResponse response = postLogin(email);
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("/app/links/new");
        String header = response.getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(h -> h.startsWith(WebSessionRepository.COOKIE_NAME + "="))
                .findFirst().orElseThrow();
        String pair = header.split(";", 2)[0];
        return new Cookie(WebSessionRepository.COOKIE_NAME, pair.substring(pair.indexOf('=') + 1));
    }

    /** The page is served to the session (whatever it renders), rather than redirecting to sign-in. */
    private void assertSignedIn(Cookie cookie) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/app/links/new").cookie(cookie))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isNotEqualTo(302);
        assertThat(response.getRedirectedUrl()).isNull();
    }

    private void assertSentToLogin(Cookie cookie) throws Exception {
        mockMvc.perform(get("/app/links/new").cookie(cookie))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
    }

    private String emailOf(String prefix) {
        return prefix + "." + UUID.randomUUID() + "@example.com";
    }

    @Test
    void idleFor31MinutesRedirectsToLogin() throws Exception {
        String email = emailOf("web-idle");
        accountService.register(email, VALID);
        Cookie cookie = signIn(email);
        assertSignedIn(cookie);

        clock.advance(Duration.ofMinutes(29));
        assertSignedIn(cookie);

        clock.advance(Duration.ofMinutes(31));
        assertSentToLogin(cookie);
    }

    @Test
    void after8HoursRedirectsToLoginDespiteActivity() throws Exception {
        String email = emailOf("web-lifetime");
        accountService.register(email, VALID);
        Cookie cookie = signIn(email);

        // 16 x 29 min = 7 h 44 min of continuous activity keeps the session alive.
        for (int i = 0; i < 16; i++) {
            clock.advance(Duration.ofMinutes(29));
            assertSignedIn(cookie);
        }

        clock.advance(Duration.ofMinutes(17)); // 8 h 1 min after sign-in, last activity 17 min ago
        assertSentToLogin(cookie);
    }

    @Test
    void accountRevokedAfterSignInRedirectsToLogin() throws Exception {
        String email = emailOf("web-revoked-later");
        ApiKey account = accountService.register(email, VALID);
        Cookie cookie = signIn(email);
        assertSignedIn(cookie);

        apiKeyService.revoke(account.id());

        assertSentToLogin(cookie);
        // A new sign-in of the revoked account is refused like any wrong credentials.
        assertThat(postLogin(email).getStatus()).isEqualTo(401);
    }
}
