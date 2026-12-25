package com.acme.shortener.domain;

import java.time.Instant;

/**
 * Only what a redirect needs: the destination and the optional expiry. This is all the redirect cache
 * stores; {@code expiresAt} is null when the link never expires.
 */
public record RedirectTarget(String targetUrl, Instant expiresAt) {

    public static RedirectTarget of(Link link) {
        return new RedirectTarget(link.targetUrl(), link.expiresAt());
    }

    /** True when the link has an expiry and {@code now} is at or after it. */
    public boolean isExpiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
