package com.acme.shortener.web;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.format.annotation.DateTimeFormat;

/**
 * The create-link form of the web interface ({@code POST /app/links/new}). The same rules as
 * {@link CreateLinkRequest}: an absolute http/https target URL and an optional alias with the same pattern.
 * {@code expiresAt} comes from a {@code datetime-local} field and is interpreted as UTC; that it lies in the
 * future is checked by the controller against the application clock. A blank alias means "no alias".
 */
public record CreateLinkForm(
        @NotBlank @HttpUrl String targetUrl,
        @Pattern(regexp = "^[A-Za-z0-9_-]{3,32}$", message = "must match ^[A-Za-z0-9_-]{3,32}$") String alias,
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime expiresAt) {

    public CreateLinkForm {
        if (alias != null && alias.isBlank()) {
            alias = null;
        }
    }

    /** The expiry as an instant, interpreting the entered date and time as UTC; null when not set. */
    public Instant expiresAtUtc() {
        return expiresAt == null ? null : expiresAt.toInstant(ZoneOffset.UTC);
    }
}
