package com.acme.shortener.web;

import static com.acme.shortener.web.HtmlEscaper.e;
import static com.acme.shortener.web.PageLayout.layout;

/** The error pages (400, 403, 404, 429, 500, 503). */
public final class ErrorPages {

    public static final String TOO_MANY_REQUESTS = "Too many requests, try again later";
    public static final String LINK_NOT_FOUND = "Link not found";

    private ErrorPages() {
    }

    /** 400: the request could not be understood (e.g. a bad date range). */
    public static String badRequest(String message) {
        return message("Bad request", message == null ? "The request was not valid." : message);
    }

    /** 403: access denied, including a missing or invalid CSRF token. */
    public static String forbidden() {
        return message("Access denied",
                "This request was refused. Reload the page and try again, or sign in again.");
    }

    /** 404 with a human-readable heading, e.g. 'Link not found'. */
    public static String notFound(String heading) {
        return message(heading == null ? "Page not found" : heading,
                "Check the address, or go back to the previous page.");
    }

    /** 429 with the message the spec requires. */
    public static String tooManyRequests() {
        return message("Too many requests", TOO_MANY_REQUESTS);
    }

    /** 500: an unexpected error; no detail is shown. */
    public static String serverError() {
        return message("Something went wrong", "An unexpected error occurred. Please try again later.");
    }

    /** 503: a dependency such as the session store is unavailable. */
    public static String unavailable() {
        return message("Service temporarily unavailable", "Please try again in a few minutes.");
    }

    private static String message(String heading, String text) {
        String main = "<h1>" + e(heading) + "</h1>\n"
                + "<p role=\"alert\">" + e(text) + "</p>\n"
                + "<p><a href=\"/app/links/new\">Go to the start page</a></p>\n";
        return layout(heading, null, main);
    }
}
