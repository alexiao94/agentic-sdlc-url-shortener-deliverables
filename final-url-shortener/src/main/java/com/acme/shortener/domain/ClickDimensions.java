package com.acme.shortener.domain;

import java.util.Objects;

/**
 * Coarse, privacy-preserving dimensions of one click. Contains no raw IP address, no User-Agent
 * string and no referrer path or query.
 *
 * @param referrerDomain lowercased referrer host, or {@code unknown}
 * @param deviceClass    desktop, mobile, tablet, bot or other
 * @param browserClass   chrome, firefox, safari, edge or other
 * @param country        ISO 3166-1 alpha-2 code, or {@code unknown}
 * @param visitorHash    hex HMAC-SHA-256(analytics secret, ip|ua|UTC day), 64 characters
 */
public record ClickDimensions(
        String referrerDomain,
        String deviceClass,
        String browserClass,
        String country,
        String visitorHash) {

    public static final String UNKNOWN = "unknown";

    public ClickDimensions {
        Objects.requireNonNull(referrerDomain, "referrerDomain");
        Objects.requireNonNull(deviceClass, "deviceClass");
        Objects.requireNonNull(browserClass, "browserClass");
        Objects.requireNonNull(country, "country");
        Objects.requireNonNull(visitorHash, "visitorHash");
    }
}
