package com.acme.shortener.service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Privacy controls for click analytics. Raw IPs, user agents and full
 * referrer URLs are never stored. A visitor id is an HMAC of
 * (ip, user agent, UTC day) under a server secret: unique visitors can be
 * counted per day, but the id cannot be reversed or joined across days.
 */
public final class ClickAnonymizer {

    private final SecretKeySpec key;

    public ClickAnonymizer(String secret) {
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public String visitorId(String ip, String userAgent, Instant when) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        String day = when.atZone(ZoneOffset.UTC).toLocalDate().toString();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            byte[] digest = mac.doFinal((ip + "|" + (userAgent == null ? "" : userAgent) + "|" + day)
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** Keeps only the referring host; paths and query strings can carry personal data. */
    public static String referrerHost(String referer) {
        if (referer == null || referer.isBlank()) {
            return null;
        }
        try {
            String host = URI.create(referer.strip()).getHost();
            if (host == null) {
                return null;
            }
            host = host.toLowerCase(Locale.ROOT);
            return host.length() > 255 ? host.substring(0, 255) : host;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
