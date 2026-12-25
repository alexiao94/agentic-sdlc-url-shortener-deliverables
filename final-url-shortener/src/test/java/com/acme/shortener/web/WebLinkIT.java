package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Role;
import com.acme.shortener.repository.LinkRepository;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import com.acme.shortener.service.RedisRateLimiter;
import com.acme.shortener.service.RedisRateLimiter.Decision;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/** REQ-2: the create-link page (TC-REQ-2-1 to TC-REQ-2-7). */
class WebLinkIT extends AbstractIntegrationTest {

    private static final Pattern SHORT_URL = Pattern.compile("<span id=\"short-url\" class=\"short-url\">([^<]+)<");

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    WebSessionRepository sessions;

    @Autowired
    LinkRepository linkRepository;

    @Autowired
    RedisRateLimiter rateLimiter;

    @Autowired
    ShortenerProperties properties;

    @Autowired
    JdbcTemplate jdbc;

    private CreatedApiKey key;
    private Cookie session;

    @BeforeEach
    void signIn() {
        key = apiKeyService.create("web-link-" + UUID.randomUUID(), Role.CLIENT);
        session = new Cookie(WebSessionRepository.COOKIE_NAME, sessions.create(key.key().id()));
    }

    private static String uniqueAlias(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private long linksOf(long keyId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM links WHERE owner_key_id = ?", Long.class, keyId);
        return count == null ? 0 : count;
    }

    private MockHttpServletResponse submit(String targetUrl, String alias, String expiresAt) throws Exception {
        return mockMvc.perform(post("/app/links/new").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("targetUrl", targetUrl)
                        .param("alias", alias)
                        .param("expiresAt", expiresAt))
                .andReturn().getResponse();
    }

    private static String shortUrl(String html) {
        Matcher matcher = SHORT_URL.matcher(html);
        assertThat(matcher.find()).as("short URL rendered").isTrue();
        return matcher.group(1);
    }

    // TC-REQ-2-1
    @Test
    void formHasLabelledTargetAliasAndUtcExpiryFields() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/app/links/new").cookie(session))
                .andExpect(status().isOk())
                .andReturn().getResponse();

        assertThat(response.getContentType()).startsWith("text/html");
        String html = response.getContentAsString();
        assertThat(html).contains("<form method=\"post\" action=\"/app/links/new\"")
                .contains("name=\"_csrf\"")
                .contains("<label for=\"targetUrl\">Target URL (required)</label>")
                .containsPattern("<input id=\"targetUrl\" name=\"targetUrl\" type=\"url\" value=\"\" required")
                .contains("<label for=\"alias\">Custom alias (optional)</label>")
                .containsPattern("<input id=\"alias\" name=\"alias\" type=\"text\" value=\"\"(?! required)")
                .contains("<label for=\"expiresAt\">Expiry date and time, UTC (optional)</label>")
                .containsPattern("<input id=\"expiresAt\" name=\"expiresAt\" type=\"datetime-local\" value=\"\"(?! required)")
                .contains("<button type=\"submit\">Create link</button>")
                .doesNotContain("role=\"alert\"");
    }

    // TC-REQ-2-2
    @Test
    void validCreateShowsTheShortUrlAndIsVisibleThroughTheRestApi() throws Exception {
        String alias = uniqueAlias("web");
        MockHttpServletResponse response = submit("https://example.com/landing?a=1&b=2", alias,
                "2099-01-02T03:04");

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        String expectedShortUrl = "http://localhost/" + alias;
        assertThat(shortUrl(html)).isEqualTo(expectedShortUrl);
        assertThat(html).contains("<a id=\"short-url-link\" href=\"" + expectedShortUrl + "\">"
                        + expectedShortUrl + "</a>")
                .contains("data-copy-target=\"short-url\"")
                .contains("<a id=\"analytics-link\" href=\"/app/links/" + alias + "/analytics\">")
                .contains("<time datetime=\"2099-01-02T03:04:00Z\">2099-01-02T03:04:00Z</time>")
                .contains("https://example.com/landing?a=1&amp;b=2");

        String json = mockMvc.perform(get("/api/v1/links/" + alias)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key.plaintext()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat((String) JsonPath.read(json, "$.shortUrl")).isEqualTo(expectedShortUrl);
        assertThat((String) JsonPath.read(json, "$.targetUrl")).isEqualTo("https://example.com/landing?a=1&b=2");
        assertThat((String) JsonPath.read(json, "$.expiresAt")).isEqualTo("2099-01-02T03:04:00Z");
    }

    @Test
    void createWithoutAliasOrExpiryGeneratesACode() throws Exception {
        MockHttpServletResponse response = submit("http://example.org/page", "", "");

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        String shortUrl = shortUrl(html);
        assertThat(shortUrl).matches("http://localhost/[A-Za-z0-9]{7}");
        assertThat(html).contains("<dd id=\"expires-at\">Never</dd>");
        String code = shortUrl.substring(shortUrl.lastIndexOf('/') + 1);
        mockMvc.perform(get("/api/v1/links/" + code).header(HttpHeaders.AUTHORIZATION, "Bearer " + key.plaintext()))
                .andExpect(status().isOk());
        assertThat(linksOf(key.key().id())).isEqualTo(1);
    }

    // TC-REQ-2-3
    @Test
    void createdLinkIsOwnedByTheSignedInKeyLikeARestCreatedLink() throws Exception {
        String webAlias = uniqueAlias("own-web");
        String restAlias = uniqueAlias("own-rest");
        String target = "https://example.com/owned";

        assertThat(submit(target, webAlias, "").getStatus()).isEqualTo(200);
        mockMvc.perform(post("/api/v1/links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + key.plaintext())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"" + target + "\",\"alias\":\"" + restAlias + "\"}"))
                .andExpect(status().isCreated());

        String sql = "SELECT owner_key_id, target_url, custom_alias, expires_at, deleted_at FROM links WHERE code = ?";
        Map<String, Object> web = jdbc.queryForMap(sql, webAlias);
        Map<String, Object> rest = jdbc.queryForMap(sql, restAlias);
        assertThat(((Number) web.get("owner_key_id")).longValue()).isEqualTo(key.key().id());
        assertThat(web).isEqualTo(rest);
    }

    // TC-REQ-2-4
    @Test
    void invalidTargetUrlRerendersTheFormWithAnInlineErrorAndNoLink() throws Exception {
        String alias = uniqueAlias("bad-url");
        MockHttpServletResponse response = submit("ftp://example.com/file", alias, "2099-05-06T07:08");

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        assertThat(html).contains("<p id=\"targetUrl-error\" class=\"error\" role=\"alert\">")
                .contains(WebLinkController.TARGET_URL_ERROR)
                .containsPattern("<input id=\"targetUrl\" name=\"targetUrl\" type=\"url\" "
                        + "value=\"ftp://example.com/file\"[^>]*aria-describedby=\"targetUrl-hint targetUrl-error\" "
                        + "aria-invalid=\"true\"")
                .contains("value=\"" + alias + "\"")
                .contains("value=\"2099-05-06T07:08\"")
                .doesNotContain("alias-error")
                .doesNotContain("short-url-link");
        assertThat(linksOf(key.key().id())).isZero();

        MockHttpServletResponse blank = submit("", "", "");
        assertThat(blank.getStatus()).isEqualTo(200);
        assertThat(blank.getContentAsString()).contains("targetUrl-error");
        assertThat(linksOf(key.key().id())).isZero();
    }

    @Test
    void invalidAliasPatternIsAnInlineError() throws Exception {
        MockHttpServletResponse response = submit("https://example.com/", "a b", "");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).contains("<p id=\"alias-error\" class=\"error\" role=\"alert\">")
                .contains("aria-describedby=\"alias-hint alias-error\"")
                .contains("value=\"https://example.com/\"");
        assertThat(linksOf(key.key().id())).isZero();
    }

    // TC-REQ-2-5
    @Test
    void takenAliasShowsAlreadyInUseAndPersistsNothing() throws Exception {
        CreatedApiKey other = apiKeyService.create("web-link-other", Role.CLIENT);
        String alias = uniqueAlias("taken");
        linkRepository.insert(alias, "https://example.com/first", other.key().id(), true, null);

        MockHttpServletResponse response = submit("https://example.com/second", alias, "");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString())
                .contains("role=\"alert\">This alias is already in use</p>")
                .contains("aria-describedby=\"alias-hint alias-error\"")
                .contains("value=\"https://example.com/second\"")
                .doesNotContain("example.com/first");
        assertThat(linksOf(key.key().id())).isZero();
    }

    // TC-REQ-2-5
    @Test
    void reservedAliasesIncludingAppShowReservedAndPersistNothing() throws Exception {
        for (String alias : new String[] {"app", "APP", "api", "actuator"}) {
            MockHttpServletResponse response = submit("https://example.com/", alias, "");

            assertThat(response.getStatus()).as(alias).isEqualTo(200);
            assertThat(response.getContentAsString()).as(alias)
                    .contains("role=\"alert\">This alias is reserved</p>")
                    .contains("value=\"" + alias + "\"");
        }
        assertThat(linksOf(key.key().id())).isZero();
    }

    // TC-REQ-2-6
    @Test
    void pastExpiryIsAnInlineErrorAndPersistsNothing() throws Exception {
        MockHttpServletResponse response = submit("https://example.com/", uniqueAlias("past"), "2001-01-01T00:00");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString())
                .contains("<p id=\"expiresAt-error\" class=\"error\" role=\"alert\">"
                        + WebLinkController.EXPIRY_PAST_ERROR + "</p>")
                .contains("aria-describedby=\"expiresAt-hint expiresAt-error\"")
                .contains("value=\"2001-01-01T00:00\"");
        assertThat(linksOf(key.key().id())).isZero();

        MockHttpServletResponse garbled = submit("https://example.com/", "", "not-a-date");
        assertThat(garbled.getStatus()).isEqualTo(200);
        assertThat(garbled.getContentAsString()).contains("expiresAt-error")
                .contains(WebLinkController.EXPIRY_FORMAT_ERROR)
                .contains("value=\"not-a-date\"");
        assertThat(linksOf(key.key().id())).isZero();
    }

    // TC-REQ-2-7
    @Test
    void exhaustedWriteBucketGives429AndPersistsNothing() throws Exception {
        int limit = properties.rateLimit().writePerMinute();
        String keyId = String.valueOf(key.key().id());
        MockHttpServletResponse limited = null;
        long before = 0;
        // Fill the key's shared write bucket; retry if a minute boundary resets it before the page request.
        for (int attempt = 0; attempt < 3 && limited == null; attempt++) {
            Decision decision;
            do {
                decision = rateLimiter.check(RateLimitFilter.BUCKET_WRITE, keyId, limit);
            } while (decision.count() < limit);
            before = linksOf(key.key().id());
            MockHttpServletResponse response = submit("https://example.com/limited", uniqueAlias("rl"), "");
            if (response.getStatus() == 429) {
                limited = response;
            }
        }

        assertThat(limited).isNotNull();
        assertThat(Long.parseLong(limited.getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1L, 60L);
        assertThat(limited.getContentType()).startsWith("text/html");
        assertThat(limited.getContentAsString()).contains("Too many requests, try again later");
        assertThat(linksOf(key.key().id())).isEqualTo(before);
    }

    @Test
    void scriptPayloadsInUrlAndAliasAreRenderedEscaped() throws Exception {
        String url = "https://example.com/?q=<script>alert(1)</script>";
        String alias = "\"><script>alert(2)</script>";

        MockHttpServletResponse response = submit(url, alias, "\"><script>alert(3)</script>");

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        assertThat(html).doesNotContain("<script>alert")
                .doesNotContain("\"><script")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;")
                .contains("&quot;&gt;&lt;script&gt;alert(2)&lt;/script&gt;")
                .contains("&quot;&gt;&lt;script&gt;alert(3)&lt;/script&gt;");
        assertThat(linksOf(key.key().id())).isZero();
    }

    @Test
    void unauthenticatedPostRedirectsToLoginAndPersistsNothing() throws Exception {
        mockMvc.perform(post("/app/links/new").with(csrf())
                        .param("targetUrl", "https://example.com/").param("alias", uniqueAlias("anon")))
                .andExpect(status().isFound());
        assertThat(linksOf(key.key().id())).isZero();
    }
}
