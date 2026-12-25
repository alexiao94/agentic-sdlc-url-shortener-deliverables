package com.acme.shortener.web;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;

/** Body of POST /api/v1/links. */
@Schema(description = "A link to create")
public record CreateLinkRequest(
        @Schema(description = "Absolute http or https URL, at most 2048 characters",
                example = "https://example.com/a", requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 2048)
        @NotBlank @HttpUrl String targetUrl,

        @Schema(description = "Optional custom alias used as the short code", example = "my-promo",
                pattern = "^[A-Za-z0-9_-]{3,32}$")
        @Pattern(regexp = "^[A-Za-z0-9_-]{3,32}$", message = "must match ^[A-Za-z0-9_-]{3,32}$") String alias,

        @Schema(description = "Optional ISO-8601 expiry time in the future", example = "2030-01-01T00:00:00Z")
        @Future OffsetDateTime expiresAt) {
}
