package com.acme.shortener.web.dto;

import java.time.Instant;

import com.acme.shortener.domain.Link;

public record LinkResponse(String code, String shortUrl, String url, Instant createdAt, boolean disabled) {

    public static LinkResponse from(Link link, String shortUrl) {
        return new LinkResponse(link.code(), shortUrl, link.url(), link.createdAt(), link.disabled());
    }
}
