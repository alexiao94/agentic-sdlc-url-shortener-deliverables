package com.acme.shortener.config;

import java.net.URI;
import java.util.Set;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * All tunables in one immutable, validated record (bound from {@code shortener.*}).
 * A bad value fails application start-up instead of failing at request time.
 */
@Validated
@ConfigurationProperties(prefix = "shortener")
public record ShortenerProperties(
        @DefaultValue("http://localhost:8080") @NotBlank String baseUrl,
        @DefaultValue("7") @Min(5) @Max(16) int codeLength,
        @DefaultValue("2048") @Min(64) int maxUrlLength,
        @DefaultValue("60") @Min(0) int createRatePerMinute,
        @DefaultValue Set<String> apiKeys,
        @DefaultValue("dev-only-analytics-secret") @NotBlank String analyticsSecret,
        @DefaultValue("10000") @Min(0) int cacheSize,
        @DefaultValue("true") boolean blockPrivateHosts,
        @DefaultValue("true") boolean asyncAnalytics) {

    public String baseUrlNormalized() {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    public String ownHost() {
        String host = URI.create(baseUrl).getHost();
        return host == null ? null : host.toLowerCase();
    }
}
