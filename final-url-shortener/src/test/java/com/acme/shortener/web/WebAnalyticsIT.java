package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-3, NFR-2: the read-only analytics page (TC-REQ-3-1 to TC-REQ-3-7). Clicks are seeded through
 * {@link ClickRepository}, and the page is compared with {@code GET /api/v1/links/{code}/analytics} for the
 * same key and range.
 */
class WebAnalyticsIT extends AbstractIntegrationTest {

    private static final String TARGET = "https://example.com/landing?campaign=<script>alert(1)</script>&x=1";
    private static final Pattern ROW = Pattern.compile("<tr><th scope=\"row\">([^<]*)</th><td>(\\d+)</td></tr>");
    private static final Pattern TOTAL = Pattern.compile("id=\"total-clicks\">(\\d+)<");

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    WebSessionRepository sessions;

    @Autowired
    LinkRepository linkRepository;

    @Autowired
    ClickRepository clickRepository;

    private CreatedApiKey owner;
    private Link link;

    @BeforeEach
    void createLink() {
        owner = apiKeyService.create("web-analytics-owner", Role.CLIENT);
        String code = "wa-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        link = linkRepository.insert(code, TARGET, owner.key().id(), true, null);
    }

    private Cookie sessionFor(CreatedApiKey key) {
        return new Cookie(WebSessionRepository.COOKIE_NAME, sessions.create(key.key().id()));
    }

    private String pageUrl() {
        return "/app/links/" + link.code() + "/analytics";
    }

    private ClickEvent click(String at, String referrer, String country) {
        return ClickEvent.of(link.code(), link.id(), Instant.parse(at),
                new ClickDimensions(referrer, "desktop", "chrome", country, "a".repeat(64)));
    }

    private void seedClicks() {
        List<ClickEvent> events = new ArrayList<>();
        events.add(click("2025-01-10T08:00:00Z", "news.site.com", "DE"));
        events.add(click("2025-01-10T09:00:00Z", "unknown", "DE"));
        events.add(click("2025-01-10T23:59:59Z", "news.site.com", "US"));
        events.add(click("2025-01-11T00:00:00Z", "news.site.com", "US"));
        events.add(click("2025-01-11T12:00:00Z", "blog.example.org", "FR"));
        events.add(click("2025-01-12T12:00:00Z", "news.site.com", "US"));
        // Outside the requested range.
        events.add(click("2025-01-20T12:00:00Z", "outside.example", "JP"));
        assertThat(clickRepository.insertBatch(events)).isEqualTo(events.size());
    }

    private String apiJson(String from, String to) throws Exception {
        return mockMvc.perform(get("/api/v1/links/" + link.code() + "/analytics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + owner.plaintext())
                        .param("from", from).param("to", to))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static String section(String html, String tableId) {
        int start = html.indexOf("<table id=\"" + tableId + "\"");
        assertThat(start).as("table %s present", tableId).isNotNegative();
        int end = html.indexOf("</table>", start);
        return html.substring(start, end);
    }

    private static Map<String, Long> rows(String tableHtml) {
        Map<String, Long> rows = new LinkedHashMap<>();
        Matcher matcher = ROW.matcher(tableHtml);
        while (matcher.find()) {
            rows.put(matcher.group(1), Long.parseLong(matcher.group(2)));
        }
        return rows;
    }

    private static Map<String, Long> jsonRows(String json, String array, String labelField) {
        List<Map<String, Object>> items = JsonPath.read(json, "$." + array);
        Map<String, Long> rows = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            rows.put(String.valueOf(item.get(labelField)), ((Number) item.get("count")).longValue());
        }
        return rows;
    }

    private static long total(String html) {
        Matcher matcher = TOTAL.matcher(html);
        assertThat(matcher.find()).as("total rendered").isTrue();
        return Long.parseLong(matcher.group(1));
    }

    private MockHttpServletResponse page(Cookie session, String from, String to) throws Exception {
        var request = get(pageUrl()).cookie(session);
        if (from != null) {
            request.param("from", from);
        }
        if (to != null) {
            request.param("to", to);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    // TC-REQ-3-1
    @Test
    void ownerSeesTotalAndDailyTableEqualToTheAnalyticsApi() throws Exception {
        seedClicks();
        String json = apiJson("2025-01-10", "2025-01-13");

        MockHttpServletResponse response = page(sessionFor(owner), "2025-01-10", "2025-01-13");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/html");
        String html = response.getContentAsString();
        assertThat(total(html)).isEqualTo(((Number) JsonPath.read(json, "$.total")).longValue()).isEqualTo(6);
        String daily = section(html, "daily-clicks");
        assertThat(daily).contains("<caption>").contains("<th scope=\"col\">Date</th>");
        assertThat(rows(daily)).containsExactlyEntriesOf(jsonRows(json, "daily", "date"));
        Map<String, Long> expected = new LinkedHashMap<>();
        expected.put("2025-01-10", 3L);
        expected.put("2025-01-11", 2L);
        expected.put("2025-01-12", 1L);
        expected.put("2025-01-13", 0L);
        assertThat(rows(daily)).containsExactlyEntriesOf(expected);
        // The target URL is escaped text, never a link or raw markup.
        assertThat(html).contains(HtmlEscaper.e(TARGET))
                .doesNotContain("<script>alert(1)")
                .doesNotContain("href=\"https://example.com");
        assertThat(response.getHeader("Content-Security-Policy")).contains("script-src 'self'");
    }

    // TC-REQ-3-2
    @Test
    void topReferrersAndCountriesEqualTheAnalyticsApi() throws Exception {
        seedClicks();
        String json = apiJson("2025-01-10", "2025-01-13");

        String html = page(sessionFor(owner), "2025-01-10", "2025-01-13").getContentAsString();

        Map<String, Long> referrers = rows(section(html, "referrers"));
        Map<String, Long> countries = rows(section(html, "countries"));
        assertThat(referrers).containsExactlyEntriesOf(jsonRows(json, "referrers", "domain"));
        assertThat(countries).containsExactlyEntriesOf(jsonRows(json, "countries", "country"));
        assertThat(referrers).containsEntry("news.site.com", 4L).containsEntry("blog.example.org", 1L)
                .doesNotContainKey("outside.example");
        assertThat(countries).containsEntry("US", 3L).containsEntry("DE", 2L).containsEntry("FR", 1L)
                .doesNotContainKey("JP");
    }

    // TC-REQ-3-3
    @Test
    void pageHasNoFormOrControlOtherThanSignOut() throws Exception {
        seedClicks();
        String html = page(sessionFor(owner), "2025-01-10", "2025-01-13").getContentAsString();

        Matcher forms = Pattern.compile("<form[^>]*>").matcher(html);
        List<String> found = new ArrayList<>();
        while (forms.find()) {
            found.add(forms.group());
        }
        assertThat(found).containsExactly("<form class=\"sign-out\" method=\"post\" action=\"/app/logout\">");
        assertThat(html.split("<button", -1)).hasSize(2);
        assertThat(html).contains(">Sign out</button>")
                .doesNotContain("<input type=\"text\"")
                .doesNotContain("<select")
                .doesNotContain("<textarea")
                .doesNotContainPattern("(?i)method=\"(put|delete|patch)\"")
                .doesNotContainPattern("\\son[a-z]+=")
                .doesNotContain("style=");
    }

    // TC-REQ-3-4
    @Test
    void linkWithoutClicksShowsNoClicksYetAndZero() throws Exception {
        MockHttpServletResponse response = page(sessionFor(owner), null, null);

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        assertThat(html).contains("No clicks yet");
        assertThat(total(html)).isZero();
        // The default range is the last 30 UTC days ending today.
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        assertThat(html).contains("datetime=\"" + today.minusDays(29) + "\"")
                .contains("datetime=\"" + today + "\"");
    }

    // TC-REQ-3-5
    @Test
    void anotherClientsOrAnOperatorsRequestGets404WithoutData() throws Exception {
        seedClicks();
        CreatedApiKey otherClient = apiKeyService.create("web-analytics-other", Role.CLIENT);
        CreatedApiKey operator = apiKeyService.create("web-analytics-operator", Role.OPERATOR);

        for (CreatedApiKey key : List.of(otherClient, operator)) {
            MockHttpServletResponse response = page(sessionFor(key), "2025-01-10", "2025-01-13");
            assertThat(response.getStatus()).isEqualTo(404);
            String html = response.getContentAsString();
            assertThat(html).contains("Link not found")
                    .doesNotContain("example.com/landing")
                    .doesNotContain(HtmlEscaper.e(TARGET))
                    .doesNotContain("news.site.com")
                    .doesNotContain("total-clicks")
                    .doesNotContain("<table");
        }
    }

    // TC-REQ-3-6
    @Test
    void unknownCodeGivesTheLinkNotFoundPage() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/app/links/no-such-" + UUID.randomUUID()
                        .toString().substring(0, 8) + "/analytics").cookie(sessionFor(owner)))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentType()).startsWith("text/html");
        assertThat(response.getContentAsString()).contains("<h1>Link not found</h1>").contains("role=\"alert\"");
    }

    @Test
    void invalidRangeGives400Page() throws Exception {
        Cookie session = sessionFor(owner);
        List<String[]> ranges = List.of(
                new String[] {"2025-02-01", "2025-01-01"},
                new String[] {"2024-01-01", "2024-12-31"},
                new String[] {"2025-13-45", null});
        for (String[] range : ranges) {
            MockHttpServletResponse response = page(session, range[0], range[1]);
            assertThat(response.getStatus()).as("range %s..%s", range[0], range[1]).isEqualTo(400);
            assertThat(response.getContentType()).startsWith("text/html");
            assertThat(response.getContentAsString()).contains("Bad request").doesNotContain("total-clicks");
        }
    }

    // TC-REQ-3-7
    @Test
    void unauthenticatedRequestRedirectsToLogin() throws Exception {
        mockMvc.perform(get(pageUrl()))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
    }

    // NFR-2: a link with a full 365-day range of daily stats renders.
    @Test
    void fullYearRangeRenders() throws Exception {
        LocalDate to = LocalDate.of(2024, 12, 30);
        LocalDate from = to.minusDays(364);
        List<ClickEvent> events = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            events.add(click(day.atTime(12, 0).toInstant(ZoneOffset.UTC).toString(), "news.site.com", "DE"));
        }
        assertThat(clickRepository.insertBatch(events)).isEqualTo(365);
        String json = apiJson(from.toString(), to.toString());

        MockHttpServletResponse response = page(sessionFor(owner), from.toString(), to.toString());

        assertThat(response.getStatus()).isEqualTo(200);
        String html = response.getContentAsString();
        assertThat(total(html)).isEqualTo(365);
        Map<String, Long> daily = rows(section(html, "daily-clicks"));
        assertThat(daily).hasSize(365).containsExactlyEntriesOf(jsonRows(json, "daily", "date"));
    }
}
