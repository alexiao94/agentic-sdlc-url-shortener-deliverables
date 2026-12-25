package com.acme.shortener.web;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Builds the HTTP responses of the web interface: HTML media type, status and headers. */
public final class WebResponses {

    public static final MediaType HTML = new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);

    private WebResponses() {
    }

    /** A page response with the HTML content type. */
    public static ResponseEntity<String> page(HttpStatus status, String html) {
        return ResponseEntity.status(status).contentType(HTML).body(html);
    }

    /** 429 page response with {@code Retry-After}. */
    public static ResponseEntity<String> tooManyRequests(long retryAfterSeconds) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, retryAfterSeconds)))
                .contentType(HTML)
                .body(ErrorPages.tooManyRequests());
    }

    /** Writes a page directly to the servlet response (used by security handlers and filters). */
    public static void write(HttpServletResponse response, int status, String html) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(HTML.toString());
        response.getWriter().write(html);
        response.getWriter().flush();
    }
}
