package com.acme.shortener.web;

import com.acme.shortener.domain.Link;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** A link as returned by the management API. totalClicks is only present on GET. */
@Schema(description = "A short link")
public record LinkResponse(
        @Schema(description = "Short code or custom alias", example = "aB3dE5f") String code,
        @Schema(description = "Full short URL: base URL + '/' + code", example = "https://sho.rt/aB3dE5f")
                String shortUrl,
        @Schema(description = "Redirect destination", example = "https://example.com/a") String targetUrl,
        @Schema(description = "Expiry time, or null", nullable = true) Instant expiresAt,
        @Schema(description = "Creation time") Instant createdAt,
        @Schema(description = "Total recorded clicks (GET only)", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL) Long totalClicks) {

    static LinkResponse of(Link link, String baseUrl, Long totalClicks) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return new LinkResponse(link.code(), base + "/" + link.code(), link.targetUrl(), link.expiresAt(),
                link.createdAt(), totalClicks);
    }
}
