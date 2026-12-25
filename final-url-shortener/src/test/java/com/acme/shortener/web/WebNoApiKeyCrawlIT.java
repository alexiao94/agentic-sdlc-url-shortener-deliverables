package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-10, REQ-11: every page of the web interface and its script and stylesheet contain no API key value, no
 * input, label or text about an API key and no reference to the API documentation; a web session cookie alone
 * does not authenticate /api/**.
 */
class WebNoApiKeyCrawlIT extends AbstractIntegrationTest {

    private static final String PASSWORD = "Crawl-" + UUID.randomUUID();
    private static final List<String> FORBIDDEN = List.of(
            "api key", "api-key", "apikey", "api_key", "x-api-key", "swagger", "/v3/api-docs", "api.md",
            "openapi");

    @Autowired
    AccountService accountService;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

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

    private Cookie signIn(String email) throws Exception {
        MockHttpServletResponse response = login(email, PASSWORD);
        assertThat(response.getStatus()).isEqualTo(302);
        return new Cookie(WebSessionRepository.COOKIE_NAME,
                WebLoginIT.cookieValue(WebLoginIT.setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow()));
    }

    private static void assertClean(String name, String content, List<String> secrets) {
        String lower = content.toLowerCase();
        for (String word : FORBIDDEN) {
            assertThat(lower).as("%s must not contain '%s'", name, word).doesNotContain(word);
        }
        for (String secret : secrets) {
            assertThat(content).as("%s must not contain a key value", name).doesNotContain(secret);
        }
    }

    @Test
    void noPageOrAssetMentionsAnApiKeyOrTheApiDocumentation() throws Exception {
        String email = "crawl." + UUID.randomUUID() + "@example.com";
        accountService.register(email, PASSWORD);
        long accountId = accountService.verify(email, PASSWORD).orElseThrow();
        CreatedApiKey operator = apiKeyService.create("crawl-operator", Role.OPERATOR);
        CreatedApiKey legacy = apiKeyService.register("crawl.legacy." + UUID.randomUUID() + "@example.com", "Legacy");
        List<String> secrets = List.of(operator.plaintext(), legacy.plaintext());
        String alias = "crawl-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO links (code, target_url, owner_key_id, custom_alias) VALUES (?, ?, ?, true)",
                alias, "https://example.com/crawl", accountId);
        String token = accountService.issueSetPasswordLink(legacy.key().id()).token();
        Cookie session = signIn(email);

        Map<String, MockHttpServletResponse> pages = new LinkedHashMap<>();
        pages.put("login", mockMvc.perform(get("/app/login")).andReturn().getResponse());
        pages.put("register", mockMvc.perform(get("/app/register")).andReturn().getResponse());
        pages.put("home", mockMvc.perform(get("/app/links/new").cookie(session)).andReturn().getResponse());
        pages.put("links", mockMvc.perform(post("/app/links/new").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("targetUrl", "https://example.com/created"))
                .andReturn().getResponse());
        pages.put("links-invalid", mockMvc.perform(post("/app/links/new").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("targetUrl", "ftp://bad"))
                .andReturn().getResponse());
        pages.put("analytics", mockMvc.perform(get("/app/links/" + alias + "/analytics").cookie(session))
                .andReturn().getResponse());
        pages.put("password", mockMvc.perform(get("/app/password").cookie(session)).andReturn().getResponse());
        pages.put("password-changed", mockMvc.perform(get("/app/password?changed").cookie(session))
                .andReturn().getResponse());
        pages.put("set-password", mockMvc.perform(get("/app/set-password").param("token", token))
                .andReturn().getResponse());
        pages.put("invalid-link", mockMvc.perform(get("/app/set-password").param("token", "bad"))
                .andReturn().getResponse());
        pages.put("not-found", mockMvc.perform(get("/app/links/nope-" + UUID.randomUUID() + "/analytics")
                        .cookie(session))
                .andReturn().getResponse());
        pages.put("forbidden", mockMvc.perform(post("/app/login")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email).param("password", PASSWORD))
                .andReturn().getResponse());
        pages.put("wrong-credentials", login(email, "Wrong-" + UUID.randomUUID()));
        String limitedEmail = "limited." + UUID.randomUUID() + "@example.com";
        MockHttpServletResponse limited = null;
        for (int i = 0; i < 6; i++) {
            limited = login(limitedEmail, "Wrong-" + i);
        }
        pages.put("too-many-requests", limited);

        assertThat(pages.get("home").getStatus()).isEqualTo(200);
        assertThat(pages.get("analytics").getStatus()).isEqualTo(200);
        assertThat(pages.get("password").getStatus()).isEqualTo(200);
        assertThat(pages.get("set-password").getStatus()).isEqualTo(200);
        assertThat(pages.get("invalid-link").getStatus()).isEqualTo(400);
        assertThat(pages.get("forbidden").getStatus()).isEqualTo(403);
        assertThat(pages.get("wrong-credentials").getStatus()).isEqualTo(401);
        assertThat(pages.get("too-many-requests").getStatus()).isEqualTo(429);
        for (Map.Entry<String, MockHttpServletResponse> page : pages.entrySet()) {
            MockHttpServletResponse response = page.getValue();
            assertClean("page " + page.getKey(), response.getContentAsString(), secrets);
            assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).as("cookies of " + page.getKey())
                    .noneMatch(h -> secrets.stream().anyMatch(h::contains));
        }

        for (String asset : List.of("/app/assets/app.js", "/app/assets/app.css")) {
            MockHttpServletResponse response = mockMvc.perform(get(asset)).andReturn().getResponse();
            assertThat(response.getStatus()).as(asset).isEqualTo(200);
            String content = response.getContentAsString();
            assertClean(asset, content, secrets);
            if (asset.endsWith(".js")) {
                assertThat(content).doesNotContain("localStorage").doesNotContain("sessionStorage")
                        .doesNotContain("document.cookie");
            }
        }
    }

    @Test
    void aWebSessionCookieAloneGets401OnTheApi() throws Exception {
        String email = "crawl-api." + UUID.randomUUID() + "@example.com";
        accountService.register(email, PASSWORD);
        Cookie session = signIn(email);

        for (String path : List.of("/api/v1/links/abc", "/api/v1/links/abc/analytics")) {
            MockHttpServletResponse response = mockMvc.perform(get(path).cookie(session)).andReturn().getResponse();
            assertThat(response.getStatus()).as(path).isEqualTo(401);
            assertThat(response.getContentAsString()).contains("\"error\"");
        }
        MockHttpServletResponse create = mockMvc.perform(post("/api/v1/links").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/x\"}"))
                .andReturn().getResponse();
        assertThat(create.getStatus()).isEqualTo(401);
    }
}
