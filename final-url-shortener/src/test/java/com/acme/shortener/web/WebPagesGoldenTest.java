package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.shortener.web.AnalyticsResponse.CountryCount;
import com.acme.shortener.web.AnalyticsResponse.DailyCount;
import com.acme.shortener.web.AnalyticsResponse.ReferrerCount;
import com.acme.shortener.web.AuthPages.RegisterValues;
import com.acme.shortener.web.LinkPages.CreateLinkValues;
import com.acme.shortener.web.PageLayout.Csrf;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-4: every page, state and response of the web renderer is compared byte for byte with a snapshot captured
 * from the pre-refactor build (src/test/resources/golden). Responses also record status, content type and headers.
 */
class WebPagesGoldenTest {

    private static final Csrf CSRF = new Csrf("_csrf", "tok&<en\"'1");
    private static final String NASTY = "a\"><script>alert('x')</script>&b";
    private static final Map<String, String> ALL_ERRORS = Map.of(
            "email", "Bad <e-mail> & \"stuff\"", "password", "Too 'short'", "current", "Wrong <current>",
            "newPassword", "New & weak", "confirm", "Does not \"match\"",
            "targetUrl", "Bad <url>", "alias", "Alias & 'co'", "expiresAt", "In the <past>");

    static Map<String, String> cases() {
        Map<String, String> c = new TreeMap<>();
        c.put("home-anonymous", AuthPages.home(false, false));
        c.put("home-registration", AuthPages.home(true, false));
        c.put("home-signed-in", AuthPages.home(false, true));
        c.put("home-all", AuthPages.home(true, true));

        c.put("login", AuthPages.login(CSRF, false));
        c.put("login-error", AuthPages.login(CSRF, true));
        c.put("login-register-link", AuthPages.login(CSRF, false, true));
        c.put("login-error-register-link", AuthPages.login(CSRF, true, true));
        c.put("login-no-csrf", AuthPages.login(null, false));

        c.put("register-empty", AuthPages.registerForm(CSRF, RegisterValues.empty(), Map.of()));
        c.put("register-errors", AuthPages.registerForm(CSRF, new RegisterValues("me@example.com"),
                Map.of("email", ALL_ERRORS.get("email"), "password", ALL_ERRORS.get("password"))));
        c.put("register-escaped", AuthPages.registerForm(CSRF, new RegisterValues(NASTY),
                Map.of("email", "<i>bad</i>")));
        c.put("register-no-csrf", AuthPages.registerForm(null, RegisterValues.empty(), Map.of()));

        c.put("change-password", PasswordPages.changePasswordForm(CSRF, false, Map.of()));
        c.put("change-password-changed", PasswordPages.changePasswordForm(CSRF, true, Map.of()));
        c.put("change-password-errors", PasswordPages.changePasswordForm(CSRF, false, ALL_ERRORS));
        c.put("change-password-no-csrf", PasswordPages.changePasswordForm(null, false, Map.of()));

        c.put("set-password", PasswordPages.setPasswordForm(CSRF, "token-123", "", Map.of()));
        c.put("set-password-errors", PasswordPages.setPasswordForm(CSRF, "token-123", "me@example.com", ALL_ERRORS));
        c.put("set-password-escaped", PasswordPages.setPasswordForm(CSRF, NASTY, NASTY, Map.of()));
        c.put("invalid-link", PasswordPages.invalidLink());

        c.put("create-link-empty", LinkPages.createLinkForm(CSRF, CreateLinkValues.empty(), Map.of()));
        c.put("create-link-errors", LinkPages.createLinkForm(CSRF,
                new CreateLinkValues("ftp://example.com/x", "a b", "2001-01-01T00:00"), ALL_ERRORS));
        c.put("create-link-alias-taken", LinkPages.createLinkForm(CSRF,
                new CreateLinkValues("https://example.com/", "taken", ""),
                Map.of("alias", LinkPages.ALIAS_TAKEN)));
        c.put("create-link-alias-reserved", LinkPages.createLinkForm(CSRF,
                new CreateLinkValues("https://example.com/", "api", ""),
                Map.of("alias", LinkPages.ALIAS_RESERVED)));
        c.put("create-link-escaped", LinkPages.createLinkForm(CSRF,
                new CreateLinkValues(NASTY, NASTY, NASTY), Map.of()));

        c.put("link-created", LinkPages.linkCreated(CSRF, "my-code", "http://localhost/my-code",
                "https://example.com/landing?a=1&b=2", Instant.parse("2099-01-02T03:04:00Z")));
        c.put("link-created-never", LinkPages.linkCreated(CSRF, "my-code", "http://localhost/my-code",
                "https://example.com/", null));
        c.put("link-created-escaped", LinkPages.linkCreated(CSRF, "co/de&<\"'> x", "http://localhost/" + NASTY,
                NASTY, Instant.parse("2099-01-02T03:04:05.678Z")));

        c.put("analytics-no-clicks", AnalyticsPage.analytics(CSRF, "my-code", "http://localhost/my-code",
                "https://example.com/", response(0, List.of(), List.of(), List.of())));
        c.put("analytics-days-no-clicks", AnalyticsPage.analytics(CSRF, "my-code", "http://localhost/my-code",
                "https://example.com/", response(0, List.of(new DailyCount(LocalDate.parse("2025-01-10"), 0),
                        new DailyCount(LocalDate.parse("2025-01-11"), 0)), List.of(), List.of())));
        c.put("analytics-clicks", AnalyticsPage.analytics(CSRF, "my-code", "http://localhost/my-code",
                "https://example.com/", response(5,
                        List.of(new DailyCount(LocalDate.parse("2025-01-10"), 2),
                                new DailyCount(LocalDate.parse("2025-01-11"), 3)),
                        List.of(new ReferrerCount("news.site.com", 4), new ReferrerCount("unknown", 1)),
                        List.of(new CountryCount("DE", 3), new CountryCount("unknown", 2)))));
        c.put("analytics-clicks-empty-breakdowns", AnalyticsPage.analytics(CSRF, "my-code",
                "http://localhost/my-code", "https://example.com/", response(2,
                        List.of(new DailyCount(LocalDate.parse("2025-01-10"), 2)), List.of(), List.of())));
        c.put("analytics-escaped", AnalyticsPage.analytics(CSRF, NASTY, "http://localhost/" + NASTY, NASTY,
                response(1, List.of(new DailyCount(LocalDate.parse("2025-01-10"), 1)),
                        List.of(new ReferrerCount(NASTY, 1)), List.of(new CountryCount(NASTY, 1)))));

        c.put("error-bad-request", ErrorPages.badRequest("Invalid <range> & \"dates\""));
        c.put("error-bad-request-null", ErrorPages.badRequest(null));
        c.put("error-forbidden", ErrorPages.forbidden());
        c.put("error-not-found", ErrorPages.notFound(ErrorPages.LINK_NOT_FOUND));
        c.put("error-not-found-null", ErrorPages.notFound(null));
        c.put("error-not-found-escaped", ErrorPages.notFound(NASTY));
        c.put("error-too-many-requests", ErrorPages.tooManyRequests());
        c.put("error-server", ErrorPages.serverError());
        c.put("error-unavailable", ErrorPages.unavailable());

        c.put("response-page-ok.http", describe(WebResponses.page(HttpStatus.OK, "<p>x</p>")));
        c.put("response-page-not-found.http",
                describe(WebResponses.page(HttpStatus.NOT_FOUND, ErrorPages.notFound(null))));
        c.put("response-page-unauthorized.http",
                describe(WebResponses.page(HttpStatus.UNAUTHORIZED, AuthPages.login(CSRF, true, true))));
        c.put("response-too-many-requests-30.http", describe(WebResponses.tooManyRequests(30)));
        c.put("response-too-many-requests-0.http", describe(WebResponses.tooManyRequests(0)));
        c.put("response-too-many-requests-negative.http", describe(WebResponses.tooManyRequests(-5)));
        c.put("response-write-forbidden.http", describeWrite(403, ErrorPages.forbidden()));
        c.put("response-write-too-many.http", describeWrite(429, ErrorPages.tooManyRequests()));
        c.put("response-write-server-error.http", describeWrite(500, ErrorPages.serverError()));
        return c;
    }

    private static AnalyticsResponse response(long total, List<DailyCount> daily, List<ReferrerCount> referrers,
            List<CountryCount> countries) {
        return new AnalyticsResponse(total, daily, referrers, List.of(), List.of(), countries);
    }

    private static String describe(ResponseEntity<String> response) {
        StringBuilder out = new StringBuilder("status: ").append(response.getStatusCode().value()).append('\n');
        Map<String, String> headers = new TreeMap<>();
        response.getHeaders().forEach((name, values) -> headers.put(name, String.join(", ", values)));
        headers.forEach((name, value) -> out.append(name).append(": ").append(value).append('\n'));
        return out.append('\n').append(response.getBody()).toString();
    }

    private static String describeWrite(int status, String html) {
        try {
            MockHttpServletResponse response = new MockHttpServletResponse();
            WebResponses.write(response, status, html);
            StringBuilder out = new StringBuilder("status: ").append(response.getStatus()).append('\n')
                    .append("contentType: ").append(response.getContentType()).append('\n')
                    .append("characterEncoding: ").append(response.getCharacterEncoding()).append('\n');
            List<String> names = new ArrayList<>(response.getHeaderNames());
            names.sort(String::compareTo);
            for (String name : names) {
                out.append(name).append(": ").append(String.join(", ", response.getHeaders(name))).append('\n');
            }
            return out.append('\n').append(response.getContentAsString()).toString();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String golden(String name) throws IOException {
        String file = "/golden/" + name + (name.endsWith(".http") ? "" : ".html");
        try (InputStream in = WebPagesGoldenTest.class.getResourceAsStream(file)) {
            assertThat(in).as("golden file %s", file).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @TestFactory
    List<DynamicTest> everyPageAndResponseEqualsItsSnapshot() {
        return cases().entrySet().stream()
                .map(entry -> DynamicTest.dynamicTest(entry.getKey(), () ->
                        assertThat(entry.getValue().getBytes(StandardCharsets.UTF_8))
                                .isEqualTo(golden(entry.getKey()).getBytes(StandardCharsets.UTF_8))))
                .collect(Collectors.toList());
    }
}
