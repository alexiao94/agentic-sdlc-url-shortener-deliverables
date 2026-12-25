package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ClickDimensions;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Turns the raw request context of a redirect into coarse {@link ClickDimensions}. The raw IP address
 * and User-Agent are used only inside {@link #extract} and never leave it: the result carries buckets,
 * the referrer host, the country and an HMAC visitor hash.
 */
@Component
public class ClickDimensionExtractor {

    private static final String HMAC = "HmacSHA256";

    private final UserAgentClassifier userAgentClassifier;
    private final ReferrerHostExtractor referrerHostExtractor;
    private final CountryResolver countryResolver;
    private final SecretKeySpec analyticsKey;

    @Autowired
    public ClickDimensionExtractor(
            UserAgentClassifier userAgentClassifier,
            ReferrerHostExtractor referrerHostExtractor,
            CountryResolver countryResolver,
            ShortenerProperties properties) {
        this(userAgentClassifier, referrerHostExtractor, countryResolver, properties.analyticsSecret());
    }

    public ClickDimensionExtractor(
            UserAgentClassifier userAgentClassifier,
            ReferrerHostExtractor referrerHostExtractor,
            CountryResolver countryResolver,
            String analyticsSecret) {
        this.userAgentClassifier = Objects.requireNonNull(userAgentClassifier);
        this.referrerHostExtractor = Objects.requireNonNull(referrerHostExtractor);
        this.countryResolver = Objects.requireNonNull(countryResolver);
        if (analyticsSecret == null || analyticsSecret.isBlank()) {
            throw new IllegalStateException("shortener.analytics-secret must be set");
        }
        this.analyticsKey = new SecretKeySpec(analyticsSecret.getBytes(StandardCharsets.UTF_8), HMAC);
    }

    /**
     * @param clientIp   the client IP (used for country and the visitor hash only), may be null
     * @param userAgent  the User-Agent header (used for buckets and the visitor hash only), may be null
     * @param referrer   the Referer header, may be null; reduced to its host
     * @param occurredAt the click time; its UTC day salts the visitor hash
     */
    public ClickDimensions extract(String clientIp, String userAgent, String referrer, Instant occurredAt) {
        Objects.requireNonNull(occurredAt, "occurredAt");
        UserAgentClassifier.Device device = userAgentClassifier.device(userAgent);
        UserAgentClassifier.Browser browser = userAgentClassifier.browser(userAgent);
        return new ClickDimensions(
                referrerHostExtractor.host(referrer),
                device.label(),
                browser.label(),
                countryResolver.resolve(clientIp),
                visitorHash(clientIp, userAgent, LocalDate.ofInstant(occurredAt, ZoneOffset.UTC)));
    }

    private String visitorHash(String clientIp, String userAgent, LocalDate utcDay) {
        String material = (clientIp == null ? "" : clientIp.trim())
                + '|' + (userAgent == null ? "" : userAgent)
                + '|' + utcDay;
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(analyticsKey);
            return HexFormat.of().formatHex(mac.doFinal(material.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
