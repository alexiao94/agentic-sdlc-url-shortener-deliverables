package com.acme.shortener.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Typed configuration under the {@code shortener} prefix. Secrets ({@code analyticsSecret},
 * {@code apiKeyPepper}) have no defaults: the service refuses to start without them.
 */
@Validated
@ConfigurationProperties("shortener")
public record ShortenerProperties(
        @NotBlank String baseUrl,
        @NotBlank String analyticsSecret,
        @NotBlank String apiKeyPepper,
        String bootstrapApiKey,
        @Valid @NotNull @DefaultValue RateLimit rateLimit,
        @Valid @NotNull @DefaultValue Analytics analytics,
        @NotNull @DefaultValue("10m") Duration redirectCacheTtl,
        @NotNull @DefaultValue({"api", "healthz", "readyz", "actuator", "v3", "swagger-ui", "app"})
                List<String> reservedAliases,
        @Valid @NotNull @DefaultValue Geoip geoip,
        @Valid @NotNull @DefaultValue Web web,
        @Valid @NotNull @DefaultValue Registration registration,
        @Valid @NotNull @DefaultValue Auth auth) {

    /** The constructor used for binding. */
    @ConstructorBinding
    public ShortenerProperties {
    }

    /** Same as the canonical constructor, with the default {@link Web}, {@link Registration} and {@link Auth}. */
    public ShortenerProperties(String baseUrl, String analyticsSecret, String apiKeyPepper, String bootstrapApiKey,
            RateLimit rateLimit, Analytics analytics, Duration redirectCacheTtl, List<String> reservedAliases,
            Geoip geoip) {
        this(baseUrl, analyticsSecret, apiKeyPepper, bootstrapApiKey, rateLimit, analytics, redirectCacheTtl,
                reservedAliases, geoip, Web.defaults(), Registration.defaults(), Auth.defaults());
    }

    /** Same as the canonical constructor, with the default {@link Registration} and {@link Auth}. */
    public ShortenerProperties(String baseUrl, String analyticsSecret, String apiKeyPepper, String bootstrapApiKey,
            RateLimit rateLimit, Analytics analytics, Duration redirectCacheTtl, List<String> reservedAliases,
            Geoip geoip, Web web) {
        this(baseUrl, analyticsSecret, apiKeyPepper, bootstrapApiKey, rateLimit, analytics, redirectCacheTtl,
                reservedAliases, geoip, web, Registration.defaults(), Auth.defaults());
    }

    /** Same as the canonical constructor, with the default {@link Auth} settings. */
    public ShortenerProperties(String baseUrl, String analyticsSecret, String apiKeyPepper, String bootstrapApiKey,
            RateLimit rateLimit, Analytics analytics, Duration redirectCacheTtl, List<String> reservedAliases,
            Geoip geoip, Web web, Registration registration) {
        this(baseUrl, analyticsSecret, apiKeyPepper, bootstrapApiKey, rateLimit, analytics, redirectCacheTtl,
                reservedAliases, geoip, web, registration, Auth.defaults());
    }

    /** Per-minute limits: writes and reads per API key, redirects per client IP. */
    public record RateLimit(
            @Positive @DefaultValue("60") int writePerMinute,
            @Positive @DefaultValue("600") int readPerMinute,
            @Positive @DefaultValue("300") int redirectPerMinute) {
    }

    /** Click pipeline sizing. */
    public record Analytics(
            @Positive @DefaultValue("100000") int bufferCapacity,
            @Positive @DefaultValue("1000000") long streamMaxLen,
            @Positive @DefaultValue("500") int batchSize) {
    }

    /** Optional country CSV; without it, country resolves to 'unknown'. */
    public record Geoip(String csvPath) {
    }

    /** Web interface sessions: idle timeout, absolute lifetime and the cookie's Secure attribute. */
    public record Web(
            @NotNull @DefaultValue("30m") Duration sessionIdleTimeout,
            @NotNull @DefaultValue("8h") Duration sessionMaxLifetime,
            @DefaultValue("true") boolean cookieSecure) {

        /** The same values as the bound defaults. */
        public static Web defaults() {
            return new Web(Duration.ofMinutes(30), Duration.ofHours(8), true);
        }
    }

    /** Self-service registration: the on/off switch and the per-client-IP hourly submission limit. */
    public record Registration(
            @DefaultValue("true") boolean enabled,
            @Positive @DefaultValue("5") int rateLimitPerHour) {

        /** The same values as the bound defaults. */
        public static Registration defaults() {
            return new Registration(true, 5);
        }
    }

    /**
     * Web password sign-in: bcrypt cost (never below 12), the optional cap on concurrent bcrypt operations
     * ({@code null} = max(2, CPU cores)), failed-attempt limits per account and per client address within the
     * failure window, and the lifetime of a set-password link.
     */
    public record Auth(
            @Min(12) @DefaultValue("12") int bcryptCost,
            @Positive @DefaultValue("5") int accountFailureLimit,
            @Positive @DefaultValue("20") int addressFailureLimit,
            @NotNull @DefaultValue("15m") Duration failureWindow,
            @NotNull @DefaultValue("24h") Duration setPasswordLinkTtl,
            @Positive Integer bcryptMaxConcurrent) {

        /** The same values as the bound defaults. */
        public static Auth defaults() {
            return new Auth(12, 5, 20, Duration.ofMinutes(15), Duration.ofHours(24), null);
        }
    }
}
