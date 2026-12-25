package com.acme.shortener.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Request to shorten a URL. Unknown JSON fields are rejected
 * ({@code spring.jackson.deserialization.fail-on-unknown-properties}).
 *
 * @param url         destination, http or https only
 * @param customAlias optional vanity code, 3-32 chars of {@code [A-Za-z0-9_-]}
 */
public record CreateLinkRequest(@NotBlank String url, String customAlias) {
}
