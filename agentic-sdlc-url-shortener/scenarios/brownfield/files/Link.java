package com.acme.shortener.domain;

import java.time.Instant;

/**
 * A short link. Immutable; state changes produce a new row version in storage.
 *
 * @param expiresAt    optional instant after which the link stops redirecting
 * @param maxClicks    optional cap on redirects
 * @param cappedClicks redirects consumed so far (maintained only when {@code maxClicks} is set)
 */
public record Link(String code, String url, Instant createdAt, boolean disabled, Instant expiresAt, Long maxClicks,
                   long cappedClicks) {

    public enum Status { ACTIVE, DISABLED, EXPIRED }

    public Status status(Instant now) {
        if (disabled) {
            return Status.DISABLED;
        }
        if (expiresAt != null && !now.isBefore(expiresAt)) {
            return Status.EXPIRED;
        }
        if (maxClicks != null && cappedClicks >= maxClicks) {
            return Status.EXPIRED;
        }
        return Status.ACTIVE;
    }

    public Long clicksRemaining() {
        return maxClicks == null ? null : Math.max(0, maxClicks - cappedClicks);
    }
}
