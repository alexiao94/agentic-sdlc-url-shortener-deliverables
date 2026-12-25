package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-8, REQ-14: change password while signed in: success, old and new passwords, wrong current, policy,
 * mismatch, CSRF, unauthenticated access, other-session invalidation, rotation of the current session and the
 * per-account failure limit.
 */
class WebPasswordChangeIT extends AbstractIntegrationTest {

    static final String OLD = "Old-" + UUID.randomUUID();
    static final String NEW = "New-" + UUID.randomUUID();
    static final String WRONG = "Wrong-" + UUID.randomUUID();

    @Autowired
    AccountService accountService;

    @Autowired
    JdbcTemplate jdbc;

    private String newAccount() {
        String email = "chg." + UUID.randomUUID() + "@example.com";
        accountService.register(email, OLD);
        return email;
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

    private Cookie session(String email) throws Exception {
        MockHttpServletResponse response = login(email, OLD);
        assertThat(response.getStatus()).isEqualTo(302);
        return new Cookie(WebSessionRepository.COOKIE_NAME,
                WebLoginIT.cookieValue(WebLoginIT.setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow()));
    }

    private MockHttpServletResponse change(Cookie session, String current, String next, String confirm)
            throws Exception {
        return mockMvc.perform(post("/app/password").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("current", current)
                        .param("newPassword", next)
                        .param("confirm", confirm))
                .andReturn().getResponse();
    }

    private int pageStatus(Cookie session) throws Exception {
        return mockMvc.perform(get("/app/links/new").cookie(session)).andReturn().getResponse().getStatus();
    }

    private String hashOf(long accountId) {
        return jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE id = ?", String.class, accountId);
    }

    @Test
    void formRequiresASessionAndHasThreeLabelledPasswordFields() throws Exception {
        MockHttpServletResponse anonymous = mockMvc.perform(get("/app/password")).andReturn().getResponse();
        assertThat(anonymous.getStatus()).isEqualTo(302);
        assertThat(anonymous.getRedirectedUrl()).isEqualTo("/app/login");

        Cookie session = session(newAccount());
        MockHttpServletResponse response = mockMvc.perform(get("/app/password").cookie(session)).andReturn()
                .getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString())
                .contains("<label for=\"current\">")
                .contains("<label for=\"newPassword\">")
                .contains("<label for=\"confirm\">")
                .contains("action=\"/app/password\"")
                .contains("name=\"_csrf\"")
                .doesNotContainIgnoringCase("api key");
    }

    @Test
    void successChangesTheHashAndTheOldPasswordStopsWorking() throws Exception {
        String email = newAccount();
        long id = accountService.verify(email, OLD).orElseThrow();
        String before = hashOf(id);
        Cookie session = session(email);

        MockHttpServletResponse response = change(session, OLD, NEW, NEW);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("/app/password?changed");
        String after = hashOf(id);
        assertThat(after).isNotEqualTo(before).startsWith("$2").doesNotContain(NEW);
        assertThat(response.getContentAsString()).doesNotContain(NEW).doesNotContain(OLD);
        assertThat(login(email, OLD).getStatus()).isEqualTo(401);
        assertThat(login(email, NEW).getStatus()).isEqualTo(302);
    }

    @Test
    void changedPageShowsAStatusMessage() throws Exception {
        Cookie session = session(newAccount());
        String html = mockMvc.perform(get("/app/password?changed").cookie(session)).andReturn().getResponse()
                .getContentAsString();
        assertThat(html).contains("Your password has been changed.");
    }

    @Test
    void wrongCurrentPasswordGives400AndChangesNothing() throws Exception {
        String email = newAccount();
        long id = accountService.verify(email, OLD).orElseThrow();
        String before = hashOf(id);
        Cookie session = session(email);

        MockHttpServletResponse response = change(session, WRONG, NEW, NEW);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("role=\"alert\"").doesNotContain(WRONG).doesNotContain(NEW);
        assertThat(hashOf(id)).isEqualTo(before);
        assertThat(login(email, OLD).getStatus()).isEqualTo(302);
    }

    @Test
    void policyViolationGives400AndChangesNothing() throws Exception {
        String email = newAccount();
        long id = accountService.verify(email, OLD).orElseThrow();
        String before = hashOf(id);
        Cookie session = session(email);

        for (String weak : new String[] {"short", "password1234", "x".repeat(80)}) {
            MockHttpServletResponse response = change(session, OLD, weak, weak);
            assertThat(response.getStatus()).as(weak).isEqualTo(400);
            assertThat(response.getContentAsString()).contains("role=\"alert\"");
        }
        assertThat(hashOf(id)).isEqualTo(before);
        assertThat(pageStatus(session)).isEqualTo(200);
    }

    @Test
    void mismatchedConfirmationGives400AndChangesNothing() throws Exception {
        String email = newAccount();
        long id = accountService.verify(email, OLD).orElseThrow();
        String before = hashOf(id);
        Cookie session = session(email);

        MockHttpServletResponse response = change(session, OLD, NEW, NEW + "x");

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("do not match");
        assertThat(hashOf(id)).isEqualTo(before);
    }

    @Test
    void missingCsrfTokenGives403AndChangesNothing() throws Exception {
        String email = newAccount();
        long id = accountService.verify(email, OLD).orElseThrow();
        String before = hashOf(id);
        Cookie session = session(email);

        MockHttpServletResponse response = mockMvc.perform(post("/app/password").cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("current", OLD)
                        .param("newPassword", NEW)
                        .param("confirm", NEW))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(hashOf(id)).isEqualTo(before);
    }

    @Test
    void unauthenticatedPostRedirectsToLogin() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/app/password").with(csrf())
                        .param("current", OLD)
                        .param("newPassword", NEW)
                        .param("confirm", NEW))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("/app/login");
    }

    @Test
    void otherSessionsDieAndTheCurrentOneIsRotatedAndStaysValid() throws Exception {
        String email = newAccount();
        Cookie current = session(email);
        Cookie other = session(email);
        assertThat(pageStatus(current)).isEqualTo(200);
        assertThat(pageStatus(other)).isEqualTo(200);

        MockHttpServletResponse response = change(current, OLD, NEW, NEW);
        assertThat(response.getStatus()).isEqualTo(302);

        String rotated = WebLoginIT.setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow();
        WebLoginIT.assertCookieAttributes(rotated, "HttpOnly", "Secure", "SameSite=Lax", "Path=/app");
        String rotatedId = WebLoginIT.cookieValue(rotated);
        assertThat(rotatedId).isNotBlank().isNotEqualTo(current.getValue());

        Cookie rotatedCookie = new Cookie(WebSessionRepository.COOKIE_NAME, rotatedId);
        assertThat(pageStatus(rotatedCookie)).isEqualTo(200);
        assertThat(pageStatus(current)).isEqualTo(302);
        assertThat(pageStatus(other)).isEqualTo(302);
        // The rotated session can change the password again.
        assertThat(change(rotatedCookie, NEW, OLD, OLD).getStatus()).isEqualTo(302);
    }

    @Test
    void wrongCurrentPasswordsCountTowardsTheAccountFailureLimit() throws Exception {
        String email = newAccount();
        Cookie session = session(email);
        for (int i = 0; i < 5; i++) {
            assertThat(change(session, WRONG + i, NEW, NEW).getStatus()).isEqualTo(400);
        }

        MockHttpServletResponse limited = change(session, OLD, NEW, NEW);

        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
        // Sign-in shares the same per-account counter.
        assertThat(login(email, OLD).getStatus()).isEqualTo(429);
    }

    @Test
    void aSuccessfulChangeRefundsItsAttempt() throws Exception {
        String email = newAccount();
        Cookie session = session(email);
        for (int i = 0; i < 4; i++) {
            assertThat(change(session, WRONG + i, NEW, NEW).getStatus()).isEqualTo(400);
        }
        MockHttpServletResponse ok = change(session, OLD, NEW, NEW);
        assertThat(ok.getStatus()).isEqualTo(302);

        Cookie rotated = new Cookie(WebSessionRepository.COOKIE_NAME,
                WebLoginIT.cookieValue(WebLoginIT.setCookie(ok, WebSessionRepository.COOKIE_NAME).orElseThrow()));
        // Still room for the fifth failure, the sixth attempt is limited.
        assertThat(change(rotated, WRONG, OLD, OLD).getStatus()).isEqualTo(400);
        assertThat(change(rotated, NEW, OLD, OLD).getStatus()).isEqualTo(429);
    }
}
