package com.acme.shortener.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One click of a successful redirect, as it travels through the Redis Stream to PostgreSQL. It carries only
 * coarse, privacy-preserving data: no raw IP address, User-Agent or referrer path.
 *
 * @param eventId     unique id; makes the insert idempotent under at-least-once delivery
 * @param code        the short code that was followed
 * @param linkId      the link id when known, otherwise null (the redirect cache stores only what a redirect
 *                    needs, so the writer resolves the id from the code, which is unique and never reused)
 * @param occurredAt  the click time (UTC instant)
 * @param dimensions  referrer host, device and browser class, country and visitor hash
 * @param visitorHash HMAC visitor hash, equal to {@code dimensions.visitorHash()}
 */
public record ClickEvent(
        UUID eventId,
        String code,
        Long linkId,
        Instant occurredAt,
        ClickDimensions dimensions,
        String visitorHash) {

    public ClickEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(dimensions, "dimensions");
        Objects.requireNonNull(visitorHash, "visitorHash");
    }

    /** A new event with a random id for a click on {@code code} at {@code occurredAt}. */
    public static ClickEvent of(String code, Long linkId, Instant occurredAt, ClickDimensions dimensions) {
        return new ClickEvent(UUID.randomUUID(), code, linkId, occurredAt, dimensions, dimensions.visitorHash());
    }
}
