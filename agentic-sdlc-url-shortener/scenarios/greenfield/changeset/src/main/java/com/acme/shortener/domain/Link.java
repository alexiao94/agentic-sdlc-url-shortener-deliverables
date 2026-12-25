package com.acme.shortener.domain;

import java.time.Instant;

/** A short link. Immutable; state changes produce a new row version in storage. */
public record Link(String code, String url, Instant createdAt, boolean disabled) {
}
