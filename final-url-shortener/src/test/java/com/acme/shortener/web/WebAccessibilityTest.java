package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.ClickDimensions;
import com.acme.shortener.domain.ClickEvent;
import com.acme.shortener.domain.Link;
import com.acme.shortener.domain.Role;
import com.acme.shortener.repository.ClickRepository;
import com.acme.shortener.repository.LinkRepository;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import com.acme.shortener.web.AuthPages.RegisterValues;
import com.acme.shortener.web.PageLayout.Csrf;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.HtmlUtils;

/**
 * Structural accessibility checks of the rendered web pages (login with and without the error, register,
 * create-link empty and with errors, the result page and the analytics page). The HTML is parsed into tags
 * and attributes and checked for: a page language, one {@code main} and a header landmark, a
 * {@code <label for>} for every form control, announced errors referenced by {@code aria-describedby}, table
 * captions and scoped header cells, and no inline style, script or event handler. The axe-core scan of the
 * running container is the CI stage {@code ci/axe-scan.sh}.
 */
class WebAccessibilityTest extends AbstractIntegrationTest {

    private static final Pattern TAG = Pattern.compile(
            "<([a-zA-Z][a-zA-Z0-9]*)((?:\\s+[^\\s=>/\"']+(?:\\s*=\\s*\"[^\"]*\")?)*)\\s*/?>");
    private static final Pattern ATTRIBUTE = Pattern.compile("([^\\s=>/\"']+)(?:\\s*=\\s*\"([^\"]*)\")?");
    private static final Set<String> CONTROLS = Set.of("input", "select", "textarea");

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    WebSessionRepository sessions;

    @Autowired
    LinkRepository linkRepository;

    @Autowired
    ClickRepository clickRepository;

    private CreatedApiKey key;
    private Cookie session;

    @BeforeEach
    void signIn() {
        key = apiKeyService.create("web-a11y-" + UUID.randomUUID(), Role.CLIENT);
        session = new Cookie(WebSessionRepository.COOKIE_NAME, sessions.create(key.key().id()));
    }

    // ---------- tiny HTML parser (the renderer escapes every attribute value) ----------

    record Tag(String name, Map<String, String> attributes, int start, int end) {

        String attr(String attribute) {
            return attributes.get(attribute);
        }

        boolean has(String attribute) {
            return attributes.containsKey(attribute);
        }

        Set<String> tokens(String attribute) {
            String value = attributes.get(attribute);
            if (value == null || value.isBlank()) {
                return Set.of();
            }
            return new HashSet<>(Arrays.asList(value.trim().split("\\s+")));
        }
    }

    static List<Tag> parse(String html) {
        List<Tag> tags = new ArrayList<>();
        Matcher tag = TAG.matcher(html);
        while (tag.find()) {
            Map<String, String> attributes = new LinkedHashMap<>();
            String raw = tag.group(2) == null ? "" : tag.group(2);
            Matcher attribute = ATTRIBUTE.matcher(raw);
            while (attribute.find()) {
                String value = attribute.group(2) == null ? "" : HtmlUtils.htmlUnescape(attribute.group(2));
                attributes.put(attribute.group(1).toLowerCase(Locale.ROOT), value);
            }
            tags.add(new Tag(tag.group(1).toLowerCase(Locale.ROOT), attributes, tag.start(), tag.end()));
        }
        return tags;
    }

    private static List<Tag> named(List<Tag> tags, String name) {
        return tags.stream().filter(t -> t.name().equals(name)).toList();
    }

    // ---------- the checks shared by every page ----------

    /** Runs every structural check on a page and returns the parsed tags for page-specific checks. */
    static List<Tag> assertAccessible(String page, String html) {
        List<Tag> tags = parse(html);
        assertThat(html).as("%s: doctype", page).startsWith("<!DOCTYPE html>");

        // Language of the page.
        List<Tag> htmlTags = named(tags, "html");
        assertThat(htmlTags).as("%s: one <html>", page).hasSize(1);
        assertThat(htmlTags.getFirst().attr("lang")).as("%s: html[lang]", page).isNotBlank();
        assertThat(named(tags, "title")).as("%s: <title>", page).hasSize(1);

        // Landmarks: exactly one main, a header (banner) outside main, and one h1 inside main.
        List<Tag> mains = named(tags, "main");
        assertThat(mains).as("%s: exactly one <main>", page).hasSize(1);
        int mainStart = mains.getFirst().start();
        int mainEnd = html.indexOf("</main>");
        assertThat(mainEnd).as("%s: </main>", page).isGreaterThan(mainStart);
        List<Tag> headers = named(tags, "header");
        assertThat(headers).as("%s: a header landmark", page).isNotEmpty();
        assertThat(headers).as("%s: the header is a banner (not inside main)", page)
                .allMatch(h -> h.start() < mainStart || h.start() > mainEnd);
        List<Tag> h1s = named(tags, "h1");
        assertThat(h1s).as("%s: one <h1>", page).hasSize(1);
        assertThat(h1s.getFirst().start()).as("%s: the h1 is in main", page).isBetween(mainStart, mainEnd);

        // Unique ids, so label/aria references are unambiguous.
        List<String> ids = tags.stream().filter(t -> t.has("id")).map(t -> t.attr("id")).toList();
        assertThat(ids).as("%s: unique ids", page).doesNotHaveDuplicates();
        Set<String> idSet = new HashSet<>(ids);

        // Every form control (except hidden fields) has exactly one <label for> matching its id.
        Map<String, Long> labelFor = new LinkedHashMap<>();
        for (Tag label : named(tags, "label")) {
            assertThat(label.attr("for")).as("%s: label has for", page).isNotBlank();
            labelFor.merge(label.attr("for"), 1L, Long::sum);
        }
        for (Tag control : tags) {
            if (!CONTROLS.contains(control.name()) || "hidden".equals(control.attr("type"))) {
                continue;
            }
            String id = control.attr("id");
            assertThat(id).as("%s: <%s name=%s> has an id", page, control.name(), control.attr("name"))
                    .isNotBlank();
            assertThat(labelFor.get(id)).as("%s: exactly one <label for=\"%s\">", page, id).isEqualTo(1L);
        }
        assertThat(labelFor.keySet()).as("%s: every label points at an element", page).isSubsetOf(idSet);

        // Buttons have an accessible name (their text).
        Matcher buttons = Pattern.compile("<button[^>]*>([^<]*)</button>").matcher(html);
        while (buttons.find()) {
            assertThat(buttons.group(1)).as("%s: button text", page).isNotBlank();
        }

        // aria-describedby references existing elements.
        Set<String> describedBy = new HashSet<>();
        for (Tag tag : tags) {
            describedBy.addAll(tag.tokens("aria-describedby"));
        }
        assertThat(describedBy).as("%s: aria-describedby targets exist", page).isSubsetOf(idSet);

        // Error messages are announced (role=alert or aria-live) and referenced by aria-describedby.
        for (Tag error : tags) {
            if (!error.tokens("class").contains("error")) {
                continue;
            }
            assertThat("alert".equals(error.attr("role")) || error.has("aria-live"))
                    .as("%s: error %s is announced", page, error.attr("id")).isTrue();
            assertThat(error.attr("id")).as("%s: error has an id", page).isNotBlank();
            assertThat(describedBy).as("%s: error %s is referenced by aria-describedby", page, error.attr("id"))
                    .contains(error.attr("id"));
        }
        // An invalid control describes its error.
        for (Tag control : tags) {
            if ("true".equals(control.attr("aria-invalid"))) {
                assertThat(control.tokens("aria-describedby"))
                        .as("%s: invalid %s points at its error", page, control.attr("id"))
                        .anyMatch(id -> tags.stream().anyMatch(t -> id.equals(t.attr("id"))
                                && t.tokens("class").contains("error")));
            }
        }

        // Tables: a caption first and scoped header cells.
        int tableSearch = 0;
        while ((tableSearch = html.indexOf("<table", tableSearch)) >= 0) {
            int close = html.indexOf("</table>", tableSearch);
            String table = html.substring(tableSearch, close);
            String afterOpen = table.substring(table.indexOf('>') + 1).stripLeading();
            assertThat(afterOpen).as("%s: table caption first", page).startsWith("<caption>");
            assertThat(afterOpen).as("%s: non-empty caption", page).doesNotStartWith("<caption></caption>");
            tableSearch = close;
        }
        for (Tag th : named(tags, "th")) {
            assertThat(th.attr("scope")).as("%s: <th scope>", page).isIn("col", "row");
        }

        // No inline style, script or event handlers (the CSP forbids them anyway).
        assertThat(named(tags, "style")).as("%s: no <style>", page).isEmpty();
        for (Tag tag : tags) {
            assertThat(tag.attributes().keySet()).as("%s: <%s> attributes", page, tag.name())
                    .doesNotContain("style")
                    .noneMatch(a -> a.startsWith("on"));
            if (tag.name().equals("script")) {
                assertThat(tag.attr("src")).as("%s: external scripts only", page).isNotBlank();
                int close = html.indexOf("</script>", tag.end());
                assertThat(html.substring(tag.end(), close)).as("%s: empty script element", page).isBlank();
            }
            if (tag.name().equals("a")) {
                assertThat(tag.attr("href")).as("%s: links have no javascript: URLs", page)
                        .doesNotStartWithIgnoringCase("javascript:");
            }
        }
        assertThat(html).as("%s: no javascript: URLs", page).doesNotContainIgnoringCase("javascript:");
        return tags;
    }

    private static List<Tag> errorsOf(List<Tag> tags) {
        return tags.stream().filter(t -> t.tokens("class").contains("error")).toList();
    }

    private String okHtml(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/html");
        return response.getContentAsString();
    }

    private MockHttpServletResponse submitLink(String targetUrl, String alias, String expiresAt) throws Exception {
        return mockMvc.perform(post("/app/links/new").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("targetUrl", targetUrl).param("alias", alias).param("expiresAt", expiresAt))
                .andReturn().getResponse();
    }

    private static Tag byId(List<Tag> tags, String id) {
        return tags.stream().filter(t -> id.equals(t.attr("id"))).findFirst().orElseThrow();
    }

    private static final Csrf CSRF = new Csrf("_csrf", "token-123");

    // ---------- the pages ----------

    @Test
    void loginPageIsAccessible() throws Exception {
        String html = okHtml(mockMvc.perform(get("/app/login")).andReturn().getResponse());

        List<Tag> tags = assertAccessible("login", html);
        assertThat(named(tags, "label")).extracting(t -> t.attr("for")).containsExactly("email", "password");
        assertThat(byId(tags, "password").attr("type")).isEqualTo("password");
        assertThat(byId(tags, "email").attr("type")).isEqualTo("email");
        assertThat(errorsOf(tags)).isEmpty();
    }

    @Test
    void loginPageWithInvalidCredentialsAnnouncesTheError() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr("10.66." + (int) (Math.random() * 250) + ".7");
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", "nobody." + UUID.randomUUID() + "@example.com")
                        .param("password", "not-a-valid-password"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(401);

        List<Tag> tags = assertAccessible("login with error", response.getContentAsString());
        assertThat(errorsOf(tags)).extracting(t -> t.attr("id")).containsExactly("password-error");
        assertThat(byId(tags, "password-error").attr("role")).isEqualTo("alert");
        Tag input = byId(tags, "password");
        assertThat(input.tokens("aria-describedby")).contains("password-error");
        assertThat(input.attr("aria-invalid")).isEqualTo("true");
    }

    @Test
    void emptyCreateLinkFormIsAccessible() throws Exception {
        String html = okHtml(mockMvc.perform(get("/app/links/new").cookie(session)).andReturn().getResponse());

        List<Tag> tags = assertAccessible("create link", html);
        assertThat(named(tags, "label")).extracting(t -> t.attr("for"))
                .containsExactly("targetUrl", "alias", "expiresAt");
        assertThat(errorsOf(tags)).isEmpty();
        // Each field's hint is associated with it.
        for (String field : List.of("targetUrl", "alias", "expiresAt")) {
            Tag input = tags.stream().filter(t -> field.equals(t.attr("id"))).findFirst().orElseThrow();
            assertThat(input.tokens("aria-describedby")).contains(field + "-hint");
        }
        // The signed-in header offers the change-password link next to the sign-out button.
        assertThat(byId(tags, "change-password-link").attr("href")).isEqualTo("/app/password");
        assertThat(html).contains(">Change password</a>").contains(">Sign out</button>");
    }

    @Test
    void createLinkFormWithErrorsAnnouncesAndReferencesEachError() throws Exception {
        String html = okHtml(submitLink("ftp://example.com/file", "a b", "2001-01-01T00:00"));

        List<Tag> tags = assertAccessible("create link with errors", html);
        assertThat(errorsOf(tags)).extracting(t -> t.attr("id"))
                .containsExactlyInAnyOrder("targetUrl-error", "alias-error", "expiresAt-error");
        for (String field : List.of("targetUrl", "alias", "expiresAt")) {
            Tag input = tags.stream().filter(t -> field.equals(t.attr("id"))).findFirst().orElseThrow();
            assertThat(input.tokens("aria-describedby")).as(field).contains(field + "-hint", field + "-error");
            assertThat(input.attr("aria-invalid")).as(field).isEqualTo("true");
        }
        for (Tag error : errorsOf(tags)) {
            assertThat(error.attr("role")).isEqualTo("alert");
        }
    }

    @Test
    void takenAliasErrorIsAnnouncedAndReferenced() throws Exception {
        String alias = "a11y-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        CreatedApiKey other = apiKeyService.create("web-a11y-other", Role.CLIENT);
        linkRepository.insert(alias, "https://example.com/first", other.key().id(), true, null);

        String html = okHtml(submitLink("https://example.com/second", alias, ""));

        List<Tag> tags = assertAccessible("create link with taken alias", html);
        assertThat(errorsOf(tags)).extracting(t -> t.attr("id")).containsExactly("alias-error");
    }

    @Test
    void resultPageIsAccessible() throws Exception {
        String alias = "a11y-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String html = okHtml(submitLink("https://example.com/landing?a=1&b=2", alias, "2099-01-02T03:04"));

        List<Tag> tags = assertAccessible("result", html);
        // The copy result is announced politely.
        Tag status = tags.stream().filter(t -> "copy-status".equals(t.attr("id"))).findFirst().orElseThrow();
        assertThat(status.attr("aria-live")).isEqualTo("polite");
        Tag copy = tags.stream().filter(t -> "copy-short-url".equals(t.attr("id"))).findFirst().orElseThrow();
        assertThat(copy.name()).isEqualTo("button");
        assertThat(copy.attr("type")).isEqualTo("button");
        assertThat(tags).anyMatch(t -> "status".equals(t.attr("role")));
        // Links have descriptive text, not "click here".
        assertThat(html).contains(">View analytics for this link</a>").doesNotContainIgnoringCase("click here");
    }

    @Test
    void analyticsPageWithClicksIsAccessible() throws Exception {
        String code = "a11y-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Link link = linkRepository.insert(code, "https://example.com/a11y", key.key().id(), true, null);
        List<ClickEvent> events = List.of(
                ClickEvent.of(code, link.id(), Instant.parse("2025-01-10T08:00:00Z"),
                        new ClickDimensions("news.site.com", "desktop", "chrome", "DE", "a".repeat(64))),
                ClickEvent.of(code, link.id(), Instant.parse("2025-01-11T08:00:00Z"),
                        new ClickDimensions("blog.example.org", "mobile", "safari", "US", "b".repeat(64))));
        assertThat(clickRepository.insertBatch(events)).isEqualTo(2);

        String html = okHtml(mockMvc.perform(get("/app/links/" + code + "/analytics").cookie(session)
                        .param("from", "2025-01-10").param("to", "2025-01-12"))
                .andReturn().getResponse());

        List<Tag> tags = assertAccessible("analytics", html);
        assertThat(named(tags, "table")).hasSize(3);
        assertThat(named(tags, "caption")).hasSize(3);
        assertThat(named(tags, "th")).filteredOn(t -> "col".equals(t.attr("scope"))).hasSize(6);
        assertThat(named(tags, "th")).filteredOn(t -> "row".equals(t.attr("scope"))).isNotEmpty();
        assertThat(named(tags, "h2")).hasSize(3);
    }

    @Test
    void analyticsPageWithoutClicksIsAccessible() throws Exception {
        String code = "a11y-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        linkRepository.insert(code, "https://example.com/a11y-empty", key.key().id(), true, null);

        String html = okHtml(mockMvc.perform(get("/app/links/" + code + "/analytics").cookie(session))
                .andReturn().getResponse());

        assertAccessible("analytics without clicks", html);
        assertThat(html).contains("No clicks yet");
    }

    @Test
    void notFoundPageIsAccessible() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/app/links/no-such-a11y/analytics").cookie(session))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        List<Tag> tags = assertAccessible("not found", response.getContentAsString());
        assertThat(tags).anyMatch(t -> "alert".equals(t.attr("role")));
    }

    // ---------- registration page ----------

    @Test
    void emptyRegisterFormIsAccessible() {
        String html = AuthPages.registerForm(CSRF, RegisterValues.empty(), Map.of());

        List<Tag> tags = assertAccessible("register", html);
        assertThat(named(tags, "label")).extracting(t -> t.attr("for")).containsExactly("email", "password");
        assertThat(errorsOf(tags)).isEmpty();
        assertThat(byId(tags, "email").attr("type")).isEqualTo("email");
        assertThat(byId(tags, "password").attr("type")).isEqualTo("password");
        assertThat(byId(tags, "password").attr("autocomplete")).isEqualTo("new-password");
        for (String field : List.of("email", "password")) {
            assertThat(byId(tags, field).tokens("aria-describedby")).contains(field + "-hint");
            assertThat(byId(tags, field).has("aria-invalid")).isFalse();
        }
        Tag hidden = tags.stream().filter(t -> "_csrf".equals(t.attr("name"))).findFirst().orElseThrow();
        assertThat(hidden.attr("type")).isEqualTo("hidden");
        assertThat(hidden.attr("value")).isEqualTo("token-123");
        assertThat(html).contains("<button type=\"submit\">Register</button>");
    }

    @Test
    void registerFormWithErrorsLinksAndAnnouncesEachError() {
        String html = AuthPages.registerForm(CSRF, new RegisterValues("not-an-email"),
                Map.of("email", "Enter a valid email address", "password", "The password is too short."));

        List<Tag> tags = assertAccessible("register with errors", html);
        assertThat(errorsOf(tags)).extracting(t -> t.attr("id"))
                .containsExactlyInAnyOrder("email-error", "password-error");
        for (Tag error : errorsOf(tags)) {
            assertThat(error.attr("role")).isEqualTo("alert");
        }
        for (String field : List.of("email", "password")) {
            assertThat(byId(tags, field).tokens("aria-describedby")).as(field)
                    .contains(field + "-hint", field + "-error");
            assertThat(byId(tags, field).attr("aria-invalid")).as(field).isEqualTo("true");
        }
        assertThat(byId(tags, "email").attr("value")).isEqualTo("not-an-email");
        assertThat(byId(tags, "password").attr("value")).isEmpty();
    }

    @Test
    void registerFormEscapesValuesAndErrors() {
        String html = AuthPages.registerForm(CSRF,
                new RegisterValues("a\"><script>x</script>@e.com"),
                Map.of("email", "<i>bad</i>"));

        assertThat(html).doesNotContain("<script>x").doesNotContain("<i>bad");
        assertThat(html).contains("&lt;i&gt;bad&lt;/i&gt;");
        assertAccessible("register escaped", html);
    }

    @Test
    void loginLinksToRegisterOnlyWhenEnabled() {
        String enabled = AuthPages.login(CSRF, false, true);
        String disabled = AuthPages.login(CSRF, false, false);

        List<Tag> enabledTags = assertAccessible("login with register link", enabled);
        assertAccessible("login without register link", disabled);
        assertThat(byId(enabledTags, "register-link").attr("href")).isEqualTo("/app/register");
        assertThat(disabled).doesNotContain("/app/register");
        assertThat(AuthPages.login(CSRF, false)).isEqualTo(disabled);
    }

    @Test
    void registerFormLinksBackToLogin() {
        List<Tag> tags = parse(AuthPages.registerForm(CSRF, RegisterValues.empty(), Map.of()));

        assertThat(byId(tags, "login-link").attr("href")).isEqualTo("/app/login");
    }

    @Test
    void noPageMentionsAnApiKeyOrLinksToTheApiDocumentation() throws Exception {
        List<String> pages = List.of(
                AuthPages.login(CSRF, true, true),
                AuthPages.registerForm(CSRF, RegisterValues.empty(), Map.of()),
                ErrorPages.tooManyRequests(),
                okHtml(mockMvc.perform(get("/app/links/new").cookie(session)).andReturn().getResponse()));

        for (String html : pages) {
            assertThat(html).doesNotContainIgnoringCase("api key")
                    .doesNotContainIgnoringCase("apikey")
                    .doesNotContain("swagger-ui")
                    .doesNotContain("v3/api-docs")
                    .doesNotContain("API.md");
        }
    }

    @Test
    void stylesheetProvidesFocusContrastAndSmallScreenRules() throws Exception {
        String css = mockMvc.perform(get("/app/assets/app.css")).andReturn().getResponse().getContentAsString();

        assertThat(css).contains(":focus-visible")
                .contains("--focus-width: 3px;")
                .contains("outline: var(--focus-width) solid var(--color-focus);")
                .contains("--color-text:").contains("--color-focus:").contains("--color-error:")
                .contains("@media (max-width: 480px)")
                .contains("min-width: 320px")
                .contains("overflow-wrap: anywhere")
                .contains("input[type=\"email\"]")
                .contains("input[type=\"password\"]")
                .doesNotContain(".api-key")
                .contains("forced-colors")
                .doesNotContainPattern("outline:\\s*(none|0)\\s*;");
    }
}
