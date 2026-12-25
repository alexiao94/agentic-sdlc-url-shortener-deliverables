package com.acme.shortener.domain;

import java.time.Instant;

/**
 * A short link. {@code code} is either a generated base62 code or a custom alias; it is never released,
 * not even by soft delete. {@code expiresAt} and {@code deletedAt} are null when not set.
 */
public record Link(
        long id,
        String code,
        String targetUrl,
        long ownerKeyId,
        boolean customAlias,
        Instant expiresAt,
        Instant createdAt,
        Instant deletedAt) {

    /** True when the link has an expiry and {@code now} is at or after it. */
    public boolean isExpiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
