package com.acme.shortener.web;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** A single-use set-password link; shown once. Holds no API key. */
@Schema(description = "A single-use set-password link for an account without a password")
public record SetPasswordLinkResponse(
        @Schema(description = "Link to give the user, under /app/set-password, carrying the one-time token")
        String url,
        @Schema(description = "When the link expires (24 hours after issue)") Instant expiresAt) {

    @Override
    public String toString() {
        return "SetPasswordLinkResponse[url=***, expiresAt=" + expiresAt + "]";
    }
}
