package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.ApiKeyService;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-1, REQ-4, REQ-9, REQ-11: a web-registered account signs in with its password, creates a link through its
 * session, owns it, and has no way into /api/** (no key, and the session cookie does not authenticate there).
 */
class WebRegistrationUsageIT extends AbstractIntegrationTest {

    private static final String VALID = "Pw-" + UUID.randomUUID();

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    private void register(String email) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID)
                        .with(r -> {
                            r.setRemoteAddr(WebRegistrationRateLimitIT.randomIp());
                            return r;
                        }))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(302);
    }

    private long accountId(String email) {
        return jdbc.queryForObject("SELECT id FROM api_keys WHERE email_hash = ?", Long.class,
                apiKeyService.hashEmail(email.toLowerCase()));
    }

    @Test
    void registeredAccountSignsInCreatesAWebLinkAndHasNoApiAccess() throws Exception {
        String email = "e2e." + UUID.randomUUID() + "@example.com";
        register(email);
        long accountId = accountId(email);

        MockHttpServletResponse login = mockMvc.perform(post("/app/login").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID)
                        .with(r -> {
                            r.setRemoteAddr(WebLoginIT.randomIp());
                            return r;
                        }))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/links/new"))
                .andReturn().getResponse();
        Cookie session = new Cookie(WebSessionRepository.COOKIE_NAME, WebLoginIT.cookieValue(
                WebLoginIT.setCookie(login, WebSessionRepository.COOKIE_NAME).orElseThrow()));

        String webAlias = "e2e-web-" + UUID.randomUUID().toString().substring(0, 8);
        MockHttpServletResponse created = mockMvc.perform(post("/app/links/new").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("targetUrl", "https://example.com/e2e")
                        .param("alias", webAlias)
                        .param("expiresAt", ""))
                .andReturn().getResponse();
        assertThat(created.getStatus()).isIn(200, 302);
        assertThat(jdbc.queryForObject("SELECT owner_key_id FROM links WHERE code = ?", Long.class, webAlias))
                .isEqualTo(accountId);

        // The account has no API key, and the web session does not authenticate the API.
        assertThat(jdbc.queryForObject("SELECT key_hash FROM api_keys WHERE id = ?", String.class, accountId))
                .isNull();
        mockMvc.perform(post("/api/v1/links").cookie(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/api\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(get("/api/v1/keys").cookie(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void anotherAccountCannotOpenTheAnalyticsOfALink() throws Exception {
        String owner = "own." + UUID.randomUUID() + "@example.com";
        String other = "oth." + UUID.randomUUID() + "@example.com";
        register(owner);
        register(other);
        String alias = "e2e-own-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO links (code, target_url, owner_key_id, custom_alias) VALUES (?, ?, ?, true)",
                alias, "https://example.com/own", accountId(owner));
        Cookie session = new Cookie(WebSessionRepository.COOKIE_NAME, signInAndGetId(other));

        mockMvc.perform(get("/app/links/" + alias + "/analytics").cookie(session))
                .andExpect(status().isNotFound());
    }

    private String signInAndGetId(String email) throws Exception {
        MockHttpServletResponse login = mockMvc.perform(post("/app/login").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID)
                        .with(r -> {
                            r.setRemoteAddr(WebLoginIT.randomIp());
                            return r;
                        }))
                .andExpect(status().isFound())
                .andReturn().getResponse();
        return WebLoginIT.cookieValue(WebLoginIT.setCookie(login, WebSessionRepository.COOKIE_NAME).orElseThrow());
    }

    @Test
    void enforcementIsUnchangedWithoutKeyOrSession() throws Exception {
        mockMvc.perform(post("/api/v1/links")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/app/links/new"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
        mockMvc.perform(post("/app/links/new").with(csrf())
                        .param("targetUrl", "https://example.com/"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
    }
}
