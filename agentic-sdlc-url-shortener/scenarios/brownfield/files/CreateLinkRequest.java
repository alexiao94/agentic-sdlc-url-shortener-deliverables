package com.acme.shortener.web.dto;

import java.time.Instant;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

/**
 * Request to shorten a URL. Unknown JSON fields are rejected
 * ({@code spring.jackson.deserialization.fail-on-unknown-properties}).
 *
 * @param url         destination, http or https only
 * @param customAlias optional vanity code, 3-32 chars of {@code [A-Za-z0-9_-]}
 * @param expiresAt   optional ISO-8601 instant, must be in the future
 * @param maxClicks   optional positive cap on the number of redirects
 */
public record CreateLinkRequest(@NotBlank String url, String customAlias, Instant expiresAt,
                                @Positive Long maxClicks) {
}
