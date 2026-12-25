package com.acme.shortener.domain;

import java.time.Instant;

/**
 * A stored account or API key. Neither the plaintext key, its hash nor the password hash is part of this
 * record, so it can be passed around and rendered safely. {@code sessionEpoch} is 0 when never changed.
 */
public record ApiKey(long id, String owner, Role role, Instant createdAt, Instant revokedAt, long sessionEpoch) {

    public ApiKey(long id, String owner, Role role, Instant createdAt, Instant revokedAt) {
        this(id, owner, role, createdAt, revokedAt, 0L);
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }
}
