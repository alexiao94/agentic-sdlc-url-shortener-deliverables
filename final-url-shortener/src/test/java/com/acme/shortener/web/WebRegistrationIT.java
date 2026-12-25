package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.service.ApiKeyService;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.test.web.support.WebTestUtils;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** REQ-1, REQ-2, REQ-3, REQ-10, REQ-14: registration with e-mail and password on the public page. */
class WebRegistrationIT extends AbstractIntegrationTest {

    /** Generated per run: long, unique and not in the common-password list. */
    private static final String VALID = "Pw-" + UUID.randomUUID();

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CookieCsrfTokenRepository webCsrfTokenRepository;

    private void useApplicationCsrfRepository() {
        MockHttpServletRequest request = new MockHttpServletRequest(context.getServletContext(), "GET",
                "/app/register");
        WebTestUtils.setCsrfTokenRepository(request, webCsrfTokenRepository);
    }

    private static String uniqueEmail() {
        return "User." + UUID.randomUUID() + "@Example.com";
    }

    private static MockHttpServletRequestBuilder withFreshIp(MockHttpServletRequestBuilder builder) {
        String ip = "10.88." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256);
        return builder.with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    private MockHttpServletResponse postRegister(String email, String secret, boolean withCsrf) throws Exception {
        MockHttpServletRequestBuilder request = withFreshIp(post("/app/register"))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("email", email)
                .param("password", secret);
        if (withCsrf) {
            request = request.with(csrf());
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM api_keys", Integer.class);
    }

    @Test
    void publicFormIsServedWithLabelsCsrfFieldSubmitButtonAndHeaders() throws Exception {
        useApplicationCsrfRepository();
        MockHttpServletResponse response = mockMvc.perform(get("/app/register")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        assertThat(html).contains("<label for=\"email\">")
                .contains("<label for=\"password\">")
                .contains("id=\"email\" name=\"email\" type=\"email\"")
                .contains("id=\"password\" name=\"password\" type=\"password\"")
                .containsPattern("name=\"_csrf\" value=\"[^\"]+\"")
                .contains("<button type=\"submit\">Register</button>")
                .contains("href=\"/app/login\"")
                .doesNotContainIgnoringCase("api key");
        assertThat(response.getHeader("Content-Security-Policy")).contains("default-src 'self'")
                .contains("script-src 'self'");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
    }

    @Test
    void loginPageLinksToRegistration() throws Exception {
        String html = mockMvc.perform(get("/app/login")).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("id=\"register-link\" href=\"/app/register\"");
    }

    @Test
    void successRedirectsToLoginAndStoresOnlyABcryptHashWithoutAnApiKey() throws Exception {
        String email = uniqueEmail();
        int before = rows();

        MockHttpServletResponse response = postRegister("  " + email + " ", VALID, true);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("/app/login");
        assertThat(response.getContentAsString()).doesNotContain(VALID);
        assertThat(rows()).isEqualTo(before + 1);

        var row = jdbc.queryForMap("SELECT key_hash, owner, role, password_hash, revoked_at FROM api_keys "
                + "WHERE email_hash = ?", apiKeyService.hashEmail(email.toLowerCase()));
        assertThat(row.get("role")).isEqualTo("CLIENT");
        assertThat(row.get("key_hash")).isNull();
        assertThat(row.get("revoked_at")).isNull();
        assertThat((String) row.get("owner")).doesNotContain("@").doesNotContain(email);
        assertThat((String) row.get("password_hash")).startsWith("$2").doesNotContain(VALID);

        // The page the redirect leads to shows no key.
        String login = mockMvc.perform(get("/app/login")).andReturn().getResponse().getContentAsString();
        assertThat(login).doesNotContainIgnoringCase("api key").doesNotContain(VALID);
    }

    @Test
    void samePasswordForTwoAccountsGivesDifferentHashes() throws Exception {
        String first = uniqueEmail();
        String second = uniqueEmail();
        assertThat(postRegister(first, VALID, true).getStatus()).isEqualTo(302);
        assertThat(postRegister(second, VALID, true).getStatus()).isEqualTo(302);

        String h1 = jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE email_hash = ?", String.class,
                apiKeyService.hashEmail(first.toLowerCase()));
        String h2 = jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE email_hash = ?", String.class,
                apiKeyService.hashEmail(second.toLowerCase()));
        assertThat(h1).isNotEqualTo(h2);
    }

    @Test
    void malformedEmailGives400WithPreservedEmailNoPasswordEchoAndNoRow() throws Exception {
        int before = rows();

        MockHttpServletResponse response = postRegister("not-an-email", VALID, true);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("id=\"email-error\"")
                .contains("role=\"alert\">Enter a valid email address<")
                .contains("value=\"not-an-email\"")
                .doesNotContain(VALID);
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void shortPasswordGives400NamingTheMinimumLength() throws Exception {
        int before = rows();
        String shortPassword = "Short-1";

        MockHttpServletResponse response = postRegister(uniqueEmail(), shortPassword, true);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("id=\"password-error\"")
                .contains("at least 12 characters")
                .doesNotContain(shortPassword);
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void commonPasswordInAnyCaseGives400() throws Exception {
        int before = rows();

        for (String common : new String[] {"password1234", "PassWord1234"}) {
            MockHttpServletResponse response = postRegister(uniqueEmail(), common, true);
            assertThat(response.getStatus()).as(common).isEqualTo(400);
            assertThat(response.getContentAsString()).as(common).contains("too common");
        }
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void passwordOver72BytesGives400() throws Exception {
        int before = rows();

        MockHttpServletResponse response = postRegister(uniqueEmail(), "a1".repeat(37), true);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("72 bytes");
        assertThat(rows()).isEqualTo(before);
        // 72 bytes exactly is accepted.
        assertThat(postRegister(uniqueEmail(), "Qx".repeat(18) + "-" + UUID.randomUUID().toString().substring(0, 35),
                true).getStatus()).isEqualTo(302);
    }

    @Test
    void passwordEqualToTheEmailGives400() throws Exception {
        int before = rows();
        String email = "same." + UUID.randomUUID() + "@example.com";

        MockHttpServletResponse response = postRegister(email, email.toUpperCase(), true);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("same as the e-mail");
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void caseVariantDuplicateGives409NoSecondRowAndNoPasswordEcho() throws Exception {
        String email = "dup." + UUID.randomUUID() + "@example.com";
        assertThat(postRegister(email, VALID, true).getStatus()).isEqualTo(302);
        int before = rows();

        MockHttpServletResponse response = postRegister(email.toUpperCase(), VALID, true);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).contains("This email is already registered")
                .contains("id=\"email-error\"")
                .doesNotContain(VALID);
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void postWithoutCsrfTokenIsForbiddenAndCreatesNoRow() throws Exception {
        int before = rows();

        MockHttpServletResponse response = postRegister(uniqueEmail(), VALID, false);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    void registrationFormToStringRedactsTheCredentials() {
        RegistrationForm form = new RegistrationForm("someone@example.com", VALID);

        assertThat(form.toString()).doesNotContain(VALID).doesNotContain("someone@example.com");
    }
}

/** REQ-1: with registration disabled both methods give the 404 page and the login page has no link. */
@org.springframework.test.context.TestPropertySource(properties = "shortener.registration.enabled=false")
class WebRegistrationDisabledIT extends AbstractIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void disabledRegistrationGives404AndNoLink() throws Exception {
        int before = jdbc.queryForObject("SELECT count(*) FROM api_keys", Integer.class);

        assertThat(mockMvc.perform(get("/app/register")).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(mockMvc.perform(post("/app/register").with(csrf())
                        .param("email", "off@example.com").param("password", "Pw-" + UUID.randomUUID()))
                .andReturn().getResponse().getStatus()).isEqualTo(404);
        String login = mockMvc.perform(get("/app/login")).andReturn().getResponse().getContentAsString();
        assertThat(login).doesNotContain("/app/register");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys", Integer.class)).isEqualTo(before);
    }
}
