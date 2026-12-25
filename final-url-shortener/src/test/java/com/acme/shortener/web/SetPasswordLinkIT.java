package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.MutableClock;
import com.acme.shortener.domain.Role;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-12, REQ-13, REQ-10, REQ-14: a legacy account sets its password through an operator-issued link: the form,
 * success, sign-in with the previous links visible, reuse, expiry (MutableClock), malformed and unknown tokens,
 * policy violation keeping the token, e-mail checks and the legacy API key.
 */
@Import(SetPasswordLinkIT.ClockTestConfiguration.class)
class SetPasswordLinkIT extends AbstractIntegrationTest {

    private static final Instant START = Instant.parse("2032-05-01T10:00:00Z");
    static final String PASSWORD = "Set-" + UUID.randomUUID();

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(START);
        }
    }

    @Autowired
    AccountService accountService;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MutableClock clock;

    @BeforeEach
    void pinClock() {
        clock.set(START);
    }

    private static String uniqueEmail() {
        return "legacy." + UUID.randomUUID() + "@example.com";
    }

    private String issue(long accountId) {
        return accountService.issueSetPasswordLink(accountId).token();
    }

    private MockHttpServletResponse submit(String token, String email, String password, String confirm)
            throws Exception {
        return mockMvc.perform(post("/app/set-password").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("token", token)
                        .param("email", email)
                        .param("password", password)
                        .param("confirm", confirm))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse page(String token) throws Exception {
        return mockMvc.perform(get("/app/set-password").param("token", token)).andReturn().getResponse();
    }

    private MockHttpServletResponse login(String email, String secret) throws Exception {
        return mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(WebLoginIT.randomIp());
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", secret))
                .andReturn().getResponse();
    }

    private String passwordHash(long id) {
        return jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE id = ?", String.class, id);
    }

    private static String normalised(String html) {
        return html.replaceAll("name=\"_csrf\" value=\"[^\"]+\"", "name=\"_csrf\" value=\"X\"");
    }

    @Test
    void validTokenShowsTheFormWithoutCachingAndWithoutAnApiKey() throws Exception {
        CreatedApiKey legacy = apiKeyService.register(uniqueEmail(), "Legacy");
        String token = issue(legacy.key().id());

        MockHttpServletResponse response = page(token);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        assertThat(response.getContentAsString())
                .contains("<label for=\"email\">")
                .contains("<label for=\"password\">")
                .contains("<label for=\"confirm\">")
                .contains("name=\"token\" value=\"" + token + "\"")
                .contains("name=\"_csrf\"")
                .doesNotContainIgnoringCase("api key")
                .doesNotContain(legacy.plaintext());
    }

    @Test
    void successSetsThePasswordThenSignInShowsThePreviousLinks() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        long id = legacy.key().id();
        String alias = "legacy-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO links (code, target_url, owner_key_id, custom_alias) VALUES (?, ?, ?, true)",
                alias, "https://example.com/legacy", id);
        String token = issue(id);

        MockHttpServletResponse response = submit(token, email, PASSWORD, PASSWORD);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("/app/login");
        assertThat(passwordHash(id)).startsWith("$2").doesNotContain(PASSWORD);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM set_password_tokens WHERE api_key_id = ? "
                + "AND consumed_at IS NOT NULL", Long.class, id)).isEqualTo(1L);

        MockHttpServletResponse signIn = login(email, PASSWORD);
        assertThat(signIn.getStatus()).isEqualTo(302);
        Cookie session = new Cookie(WebSessionRepository.COOKIE_NAME,
                WebLoginIT.cookieValue(WebLoginIT.setCookie(signIn, WebSessionRepository.COOKIE_NAME).orElseThrow()));
        MockHttpServletResponse analytics = mockMvc.perform(get("/app/links/" + alias + "/analytics").cookie(session))
                .andReturn().getResponse();
        assertThat(analytics.getStatus()).isEqualTo(200);
        assertThat(analytics.getContentAsString()).contains("https://example.com/legacy");
    }

    @Test
    void theLegacyApiKeyKeepsWorkingAfterThePasswordIsSet() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        String token = issue(legacy.key().id());
        assertThat(submit(token, email, PASSWORD, PASSWORD).getStatus()).isEqualTo(302);

        MockHttpServletResponse api = mockMvc.perform(post("/api/v1/links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + legacy.plaintext())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/api\"}"))
                .andReturn().getResponse();
        assertThat(api.getStatus()).isEqualTo(201);
    }

    @Test
    void aUsedTokenIsRejectedAndChangesNothing() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        long id = legacy.key().id();
        String token = issue(id);
        assertThat(submit(token, email, PASSWORD, PASSWORD).getStatus()).isEqualTo(302);
        String hash = passwordHash(id);

        MockHttpServletResponse again = submit(token, email, PASSWORD + "-2", PASSWORD + "-2");
        MockHttpServletResponse pageAgain = page(token);

        assertThat(again.getStatus()).isEqualTo(400);
        assertThat(again.getContentAsString()).contains("This link is invalid or has expired");
        assertThat(pageAgain.getStatus()).isEqualTo(400);
        assertThat(passwordHash(id)).isEqualTo(hash);
    }

    @Test
    void anExpiredTokenGivesTheSameGenericPage() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        long id = legacy.key().id();
        String token = issue(id);

        clock.advance(Duration.ofHours(24).plusSeconds(1));

        MockHttpServletResponse expired = page(token);
        MockHttpServletResponse post = submit(token, email, PASSWORD, PASSWORD);
        assertThat(expired.getStatus()).isEqualTo(400);
        assertThat(post.getStatus()).isEqualTo(400);
        assertThat(post.getContentAsString()).contains("This link is invalid or has expired");
        assertThat(jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE id = ?", String.class, id)).isNull();
        assertThat(login(email, PASSWORD).getStatus()).isEqualTo(401);
    }

    @Test
    void malformedAndUnknownTokensGiveTheSamePageAsAnExpiredOne() throws Exception {
        CreatedApiKey legacy = apiKeyService.register(uniqueEmail(), "Legacy");
        String token = issue(legacy.key().id());
        clock.advance(Duration.ofHours(25));
        MockHttpServletResponse expired = page(token);
        String unknownWellFormed = "A".repeat(43);

        for (String bad : new String[] {"not-a-token", unknownWellFormed, "", "x'; DROP TABLE api_keys; --"}) {
            MockHttpServletResponse response = page(bad);
            assertThat(response.getStatus()).as(bad).isEqualTo(400);
            assertThat(normalised(response.getContentAsString()))
                    .isEqualTo(normalised(expired.getContentAsString()));
            assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        }
        MockHttpServletResponse missing = mockMvc.perform(get("/app/set-password")).andReturn().getResponse();
        assertThat(missing.getStatus()).isEqualTo(400);
        assertThat(submit("not-a-token", uniqueEmail(), PASSWORD, PASSWORD).getStatus()).isEqualTo(400);
        assertThat(submit(unknownWellFormed, uniqueEmail(), PASSWORD, PASSWORD).getStatus()).isEqualTo(400);
    }

    @Test
    void policyViolationAndMismatchKeepTheTokenValid() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        long id = legacy.key().id();
        String token = issue(id);

        for (String weak : new String[] {"short", "password1234", email}) {
            MockHttpServletResponse response = submit(token, email, weak, weak);
            assertThat(response.getStatus()).as(weak).isEqualTo(400);
            assertThat(response.getContentAsString()).contains("role=\"alert\"")
                    .contains("name=\"token\" value=\"" + token + "\"");
        }
        MockHttpServletResponse mismatch = submit(token, email, PASSWORD, PASSWORD + "x");
        assertThat(mismatch.getStatus()).isEqualTo(400);
        assertThat(mismatch.getContentAsString()).contains("do not match");
        assertThat(jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE id = ?", String.class, id)).isNull();
        assertThat(page(token).getStatus()).isEqualTo(200);

        assertThat(submit(token, email, PASSWORD, PASSWORD).getStatus()).isEqualTo(302);
    }

    @Test
    void anEmailThatDoesNotMatchTheAccountIsRejectedAndTheTokenStaysValid() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        String token = issue(legacy.key().id());

        MockHttpServletResponse wrong = submit(token, uniqueEmail(), PASSWORD, PASSWORD);

        assertThat(wrong.getStatus()).isEqualTo(400);
        assertThat(page(token).getStatus()).isEqualTo(200);
        assertThat(submit(token, email, PASSWORD, PASSWORD).getStatus()).isEqualTo(302);
    }

    @Test
    void anAccountWithoutAnEmailStoresTheTypedOneAndATakenOneGives409() throws Exception {
        String taken = uniqueEmail();
        apiKeyService.register(taken, "Other");
        CreatedApiKey operatorMade = apiKeyService.create("operator-made", Role.CLIENT);
        long id = operatorMade.key().id();
        String token = issue(id);

        MockHttpServletResponse conflict = submit(token, taken, PASSWORD, PASSWORD);
        assertThat(conflict.getStatus()).isEqualTo(409);
        assertThat(page(token).getStatus()).isEqualTo(200);

        String mine = uniqueEmail();
        assertThat(submit(token, mine, PASSWORD, PASSWORD).getStatus()).isEqualTo(302);
        assertThat(login(mine, PASSWORD).getStatus()).isEqualTo(302);
    }

    @Test
    void postWithoutCsrfTokenGives403() throws Exception {
        String email = uniqueEmail();
        CreatedApiKey legacy = apiKeyService.register(email, "Legacy");
        String token = issue(legacy.key().id());

        MockHttpServletResponse response = mockMvc.perform(post("/app/set-password")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("token", token)
                        .param("email", email)
                        .param("password", PASSWORD)
                        .param("confirm", PASSWORD))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(page(token).getStatus()).isEqualTo(200);
    }

    @Test
    void aNewLinkInvalidatesTheEarlierOne() throws Exception {
        CreatedApiKey legacy = apiKeyService.register(uniqueEmail(), "Legacy");
        String first = issue(legacy.key().id());
        String second = issue(legacy.key().id());

        assertThat(page(first).getStatus()).isEqualTo(400);
        assertThat(page(second).getStatus()).isEqualTo(200);
    }
}
