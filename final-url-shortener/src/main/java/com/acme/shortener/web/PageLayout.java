package com.acme.shortener.web;

import static com.acme.shortener.web.HtmlEscaper.e;

import org.springframework.security.web.csrf.CsrfToken;

/**
 * The shared page layout (language, title, header with the change-password link and the sign-out form when
 * signed in, a {@code main} landmark). Pages contain no inline script, style or event handler: the CSP
 * forbids them.
 */
public final class PageLayout {

    static final String APP_NAME = "URL shortener";

    private PageLayout() {
    }

    /** The CSRF form field (parameter name and the token value to post). */
    public record Csrf(String parameterName, String token) {

        public static Csrf of(CsrfToken token) {
            return token == null ? null : new Csrf(token.getParameterName(), token.getToken());
        }

        /** The hidden form field carrying the token. */
        String field() {
            return "<input type=\"hidden\" name=\"" + e(parameterName) + "\" value=\"" + e(token) + "\">";
        }
    }

    /**
     * The shared layout.
     *
     * @param title   the page title (escaped here)
     * @param signOut the CSRF token for the header's sign-out form; null when no user is signed in
     * @param main    the content of {@code <main>}, built only by the page classes from escaped values
     */
    static String layout(String title, Csrf signOut, String main) {
        StringBuilder html = new StringBuilder(2048 + main.length());
        html.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n")
                .append("<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<title>").append(e(title)).append(" - ").append(e(APP_NAME)).append("</title>\n")
                .append("<link rel=\"stylesheet\" href=\"/app/assets/app.css\">\n")
                .append("<script src=\"/app/assets/app.js\" defer></script>\n")
                .append("</head>\n<body>\n")
                .append("<a class=\"skip-link\" href=\"#main\">Skip to main content</a>\n")
                .append("<header class=\"site-header\">\n")
                .append("<p class=\"brand\">").append(e(APP_NAME)).append("</p>\n");
        if (signOut != null) {
            html.append("<div class=\"account-actions\">")
                    .append("<a id=\"change-password-link\" href=\"/app/password\">Change password</a>")
                    .append("<form class=\"sign-out\" method=\"post\" action=\"/app/logout\">")
                    .append(signOut.field())
                    .append("<button type=\"submit\" class=\"button-secondary\">Sign out</button></form>")
                    .append("</div>\n");
        }
        html.append("</header>\n<main id=\"main\" tabindex=\"-1\">\n")
                .append(main)
                .append("</main>\n</body>\n</html>\n");
        return html.toString();
    }
}
