package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.ResultActions;

/**
 * REQ-4, REQ-7, REQ-11: CSRF on every form post, security headers on pages and assets, public assets,
 * session cookies rejected by the REST API and redirects unchanged. Also the public homepage entry paths.
 */
class WebSecurityIT extends AbstractIntegrationTest {

    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

    private static final String VALID = "Pw-" + UUID.randomUUID();

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    AccountService accountService;

    @Autowired
    WebSessionRepository sessions;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    JdbcTemplate jdbc;

    private int sessionCount() {
        return redis.keys("websession:*").size();
    }

    private long linksOf(long keyId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM links WHERE owner_key_id = ?", Long.class, keyId);
        return count == null ? 0 : count;
    }

    private static Cookie session(String id) {
        return new Cookie(WebSessionRepository.COOKIE_NAME, id);
    }

    private static void assertSecurityHeaders(ResultActions result) throws Exception {
        result.andExpect(header().string("Content-Security-Policy", CSP))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
    }

    // ---------- homepage entry paths ----------

    @Test
    void homepageEntryPathsArePublicButEverythingElseUnderAppStillNeedsASession() throws Exception {
        mockMvc.perform(get("/app")).andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/app/"));
        mockMvc.perform(get("/app/")).andExpect(status().isOk());
        mockMvc.perform(get("/app/assets/app.css")).andExpect(status().isOk());

        mockMvc.perform(get("/app/links/new")).andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/app/login"));
        // Only GET and HEAD are public: a POST needs CSRF and a session.
        MockHttpServletResponse csrfLess = mockMvc.perform(post("/app")).andReturn().getResponse();
        assertThat(csrfLess.getStatus()).isEqualTo(403);
        MockHttpServletResponse withCsrf = mockMvc.perform(post("/app").with(csrf())).andReturn().getResponse();
        assertThat(withCsrf.getStatus()).isEqualTo(302);
        assertThat(withCsrf.getHeader(HttpHeaders.LOCATION)).endsWith("/app/login");
        MockHttpServletResponse postLinks = mockMvc.perform(post("/app/links/new").with(csrf()))
                .andReturn().getResponse();
        assertThat(postLinks.getStatus()).isEqualTo(302);
        assertThat(postLinks.getHeader(HttpHeaders.LOCATION)).endsWith("/app/login");
    }

    @Test
    void signedInVisitorFollowsTheAppRedirectToTheHomepageWithACreateLink() throws Exception {
        CreatedApiKey key = apiKeyService.create("home-signed-in", Role.CLIENT);
        Cookie cookie = session(sessions.create(key.key().id()));

        mockMvc.perform(get("/app").cookie(cookie)).andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/app/"));
        String html = mockMvc.perform(get("/app/").cookie(cookie)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("href=\"/app/links/new\"");
    }

    // ---------- CSRF ----------

    @Test
    void loginWithoutOrWithInvalidCsrfTokenIs403AndCreatesNoSession() throws Exception {
        String email = "csrf." + UUID.randomUUID() + "@example.com";
        accountService.register(email, VALID);
        int before = sessionCount();

        for (var request : List.of(
                post("/app/login").param("email", email).param("password", VALID),
                post("/app/login").with(csrf().useInvalidToken()).param("email", email).param("password", VALID))) {
            MockHttpServletResponse response = mockMvc.perform(request.contentType(MediaType.APPLICATION_FORM_URLENCODED))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string(HttpHeaders.CONTENT_TYPE, Matchers.startsWith("text/html")))
                    .andReturn().getResponse();
            assertThat(response.getContentAsString()).contains("Access denied").doesNotContain(VALID);
            assertThat(response.getHeaders(HttpHeaders.SET_COOKIE))
                    .noneMatch(h -> h.startsWith(WebSessionRepository.COOKIE_NAME + "="));
        }
        assertThat(sessionCount()).isEqualTo(before);
    }

    @Test
    void createLinkWithoutCsrfTokenIs403AndPersistsNothing() throws Exception {
        CreatedApiKey key = apiKeyService.create("csrf-create", Role.CLIENT);
        String id = sessions.create(key.key().id());

        mockMvc.perform(post("/app/links/new").cookie(session(id))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("targetUrl", "https://example.com/csrf"))
                .andExpect(status().isForbidden());

        assertThat(linksOf(key.key().id())).isZero();
        assertThat(sessions.resolve(id)).isPresent();
    }

    @Test
    void logoutWithoutCsrfTokenIs403AndKeepsTheSession() throws Exception {
        CreatedApiKey key = apiKeyService.create("csrf-logout", Role.CLIENT);
        String id = sessions.create(key.key().id());

        MockHttpServletResponse response = mockMvc.perform(post("/app/logout").cookie(session(id)))
                .andExpect(status().isForbidden())
                .andReturn().getResponse();

        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(h -> h.startsWith(WebSessionRepository.COOKIE_NAME + "="));
        assertThat(sessions.resolve(id)).isPresent();
    }

    // ---------- headers ----------

    @Test
    void pagesCarryTheSecurityHeadersAndNoStore() throws Exception {
        assertThat(SecurityConfig.WEB_CSP).isEqualTo(CSP);
        assertSecurityHeaders(mockMvc.perform(get("/app/login"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store"))));
        assertSecurityHeaders(mockMvc.perform(get("/app/"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store"))));
        // Also on the redirect to sign-in and on the 403 page.
        assertSecurityHeaders(mockMvc.perform(get("/app/links/new")).andExpect(status().isFound()));
        assertSecurityHeaders(mockMvc.perform(post("/app/logout")).andExpect(status().isForbidden()));
    }

    @Test
    void pagesHaveNoInlineScriptStyleOrHandlers() throws Exception {
        String html = mockMvc.perform(get("/app/login")).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<script src=\"/app/assets/app.js\" defer></script>")
                .contains("<link rel=\"stylesheet\" href=\"/app/assets/app.css\">")
                .doesNotContain("<style")
                .doesNotContain("style=")
                .doesNotContainPattern("<script(?![^>]*\\bsrc=)")
                .doesNotContainPattern("\\son[a-z]+=")
                .doesNotContain("http://")
                .doesNotContain("https://");
    }

    @Test
    void assetsArePublicWithSecurityHeaders() throws Exception {
        String css = mockMvc.perform(get("/app/assets/app.css"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, Matchers.startsWith("text/css")))
                .andExpect(header().string("Content-Security-Policy", CSP))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse().getContentAsString();
        String js = mockMvc.perform(get("/app/assets/app.js"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, Matchers.containsString("javascript")))
                .andExpect(header().string("Content-Security-Policy", CSP))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse().getContentAsString();

        assertThat(css).contains(":focus-visible").contains("@media");
        assertThat(js).contains("addEventListener").doesNotContain("innerHTML");
        // Nothing is loaded from elsewhere, and no credential handling lives in the assets.
        assertThat(css + js).doesNotContain("http://").doesNotContain("https://").doesNotContain("@import");
        assertThat(js).doesNotContainIgnoringCase("apikey").doesNotContainIgnoringCase("sessionStorage")
                .doesNotContainIgnoringCase("localStorage").doesNotContain("document.cookie");
    }

    @Test
    void setPasswordPageIsPublicInTheWebChain() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/app/set-password")).andReturn().getResponse();

        assertThat(response.getRedirectedUrl()).isNull();
        assertThat(response.getStatus()).isNotEqualTo(302);
    }

    // ---------- the session does not reach the REST API ----------

    @Test
    void sessionCookieAloneIsRejectedByTheRestApi() throws Exception {
        CreatedApiKey key = apiKeyService.create("session-api", Role.OPERATOR);
        String id = sessions.create(key.key().id());

        mockMvc.perform(post("/api/v1/links").cookie(session(id))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/session\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
        mockMvc.perform(get("/api/v1/links/abcdef").cookie(session(id)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(get("/api/v1/keys").cookie(session(id)))
                .andExpect(status().isUnauthorized());

        assertThat(linksOf(key.key().id())).isZero();
    }

    // ---------- redirects unchanged ----------

    @Test
    void redirectStillAnswers302WithTheSameLocationAndNoWebHeaders() throws Exception {
        CreatedApiKey key = apiKeyService.create("web-redirect", Role.CLIENT);
        String alias = "w-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        mockMvc.perform(post("/api/v1/links").header(HttpHeaders.AUTHORIZATION, "Bearer " + key.plaintext())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/web-redirect?x=1\",\"alias\":\"" + alias + "\"}"))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/" + alias))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/web-redirect?x=1"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store")))
                .andExpect(header().doesNotExist("Content-Security-Policy"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        // A web session cookie changes nothing on the redirect path.
        mockMvc.perform(get("/" + alias).cookie(session(sessions.create(key.key().id()))))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/web-redirect?x=1"));
    }
}
