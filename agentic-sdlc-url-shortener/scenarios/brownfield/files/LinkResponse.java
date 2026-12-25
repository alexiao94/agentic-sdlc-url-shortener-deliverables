package com.acme.shortener.web.dto;

import java.time.Instant;

import com.acme.shortener.domain.Link;

/**
 * Link representation. {@code disabled} is kept for v1.0 clients; {@code status} is the
 * authoritative lifecycle state.
 */
public record LinkResponse(String code, String shortUrl, String url, Instant createdAt, boolean disabled,
                           Link.Status status, Instant expiresAt, Long maxClicks, Long clicksRemaining) {

    public static LinkResponse from(Link link, String shortUrl, Instant now) {
        return new LinkResponse(link.code(), shortUrl, link.url(), link.createdAt(), link.disabled(),
                link.status(now), link.expiresAt(), link.maxClicks(), link.clicksRemaining());
    }
}
