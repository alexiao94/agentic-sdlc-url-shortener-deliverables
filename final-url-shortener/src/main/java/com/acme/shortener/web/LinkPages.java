package com.acme.shortener.web;

import static com.acme.shortener.web.FormFields.field;
import static com.acme.shortener.web.HtmlEscaper.e;
import static com.acme.shortener.web.PageLayout.layout;

import com.acme.shortener.web.PageLayout.Csrf;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.springframework.web.util.UriUtils;

/** The create-link form and the link-created page. */
public final class LinkPages {

    static final String ALIAS_TAKEN = "This alias is already in use";
    static final String ALIAS_RESERVED = "This alias is reserved";

    private LinkPages() {
    }

    /** The values entered in the create-link form, as typed (re-rendered escaped). */
    public record CreateLinkValues(String targetUrl, String alias, String expiresAt) {

        public static CreateLinkValues empty() {
            return new CreateLinkValues("", "", "");
        }
    }

    /**
     * The create-link form. Each field's error (if any) is rendered next to it with {@code role="alert"} and
     * linked from the input by {@code aria-describedby}; the entered values are preserved, escaped.
     *
     * @param csrf   the CSRF token of this form and of the sign-out form
     * @param values the values to pre-fill
     * @param errors field name ({@code targetUrl}, {@code alias}, {@code expiresAt}) to error message
     */
    public static String createLinkForm(Csrf csrf, CreateLinkValues values, Map<String, String> errors) {
        StringBuilder main = new StringBuilder(3072);
        main.append("<h1>Create a short link</h1>\n")
                .append("<form method=\"post\" action=\"/app/links/new\" class=\"form\" novalidate>\n");
        if (csrf != null) {
            main.append(csrf.field()).append('\n');
        }
        field(main, "targetUrl", "Target URL (required)", "url", values.targetUrl(), true,
                "The full address to send visitors to, starting with http:// or https://.", errors);
        field(main, "alias", "Custom alias (optional)", "text", values.alias(), false,
                "3 to 32 letters, digits, '-' or '_'. Leave empty for a generated code.", errors);
        field(main, "expiresAt", "Expiry date and time, UTC (optional)", "datetime-local", values.expiresAt(),
                false, "Interpreted as UTC. Leave empty for a link that never expires.", errors);
        main.append("<button type=\"submit\">Create link</button>\n")
                .append("</form>\n");
        return layout("Create a short link", csrf, main.toString());
    }

    /**
     * The result of a successful creation: the short URL as text and as a link, a copy button (handled by
     * {@code app.js}), a link to the analytics page and the expiry in ISO-8601 UTC.
     */
    public static String linkCreated(Csrf signOut, String code, String shortUrl, String targetUrl,
            Instant expiresAt) {
        String analyticsHref = "/app/links/" + UriUtils.encodePathSegment(code, StandardCharsets.UTF_8)
                + "/analytics";
        StringBuilder main = new StringBuilder(2048);
        main.append("<h1>Short link created</h1>\n")
                .append("<p role=\"status\">Your short link is ready.</p>\n")
                .append("<dl class=\"link-details\">\n")
                .append("<dt>Short URL</dt>\n<dd><span id=\"short-url\" class=\"short-url\">").append(e(shortUrl))
                .append("</span></dd>\n")
                .append("<dt>Open</dt>\n<dd><a id=\"short-url-link\" href=\"").append(e(shortUrl)).append("\">")
                .append(e(shortUrl)).append("</a></dd>\n")
                .append("<dt>Destination</dt>\n<dd class=\"target-url\">").append(e(targetUrl)).append("</dd>\n")
                .append("<dt>Expires</dt>\n<dd id=\"expires-at\">");
        if (expiresAt == null) {
            main.append("Never");
        } else {
            String iso = expiresAt.toString();
            main.append("<time datetime=\"").append(e(iso)).append("\">").append(e(iso)).append("</time>");
        }
        main.append("</dd>\n</dl>\n")
                .append("<p><button type=\"button\" id=\"copy-short-url\" data-copy-target=\"short-url\" ")
                .append("data-copy-status=\"copy-status\">Copy short URL</button></p>\n")
                .append("<p id=\"copy-status\" aria-live=\"polite\"></p>\n")
                .append("<p><a id=\"analytics-link\" href=\"").append(e(analyticsHref))
                .append("\">View analytics for this link</a></p>\n")
                .append("<p><a href=\"/app/links/new\">Create another link</a></p>\n");
        return layout("Short link created", signOut, main.toString());
    }
}
