package com.acme.shortener.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.util.List;

/** Aggregated analytics of one link over an inclusive UTC day range. Breakdowns are sorted by count. */
@Schema(description = "Aggregated click analytics of a link")
public record AnalyticsResponse(
        @Schema(description = "Total clicks in the range", example = "42") long total,
        @Schema(description = "Clicks per UTC day, one entry per day of the range in ascending order")
                List<DailyCount> daily,
        @Schema(description = "Clicks per referrer host, by count descending") List<ReferrerCount> referrers,
        @Schema(description = "Clicks per device class, by count descending") List<ClassCount> devices,
        @Schema(description = "Clicks per browser class, by count descending") List<ClassCount> browsers,
        @Schema(description = "Clicks per country, by count descending") List<CountryCount> countries) {

    public AnalyticsResponse {
        daily = List.copyOf(daily);
        referrers = List.copyOf(referrers);
        devices = List.copyOf(devices);
        browsers = List.copyOf(browsers);
        countries = List.copyOf(countries);
    }

    @Schema(description = "Clicks on one UTC day")
    public record DailyCount(
            @Schema(description = "UTC day", example = "2025-01-31") LocalDate date,
            @Schema(example = "7") long count) {
    }

    @Schema(description = "Clicks from one referrer host")
    public record ReferrerCount(
            @Schema(description = "Referrer host or 'unknown'", example = "news.site.com") String domain,
            @Schema(example = "7") long count) {
    }

    @Schema(description = "Clicks of one device or browser class")
    public record ClassCount(
            @JsonProperty("class") @Schema(name = "class", description = "Class bucket", example = "mobile")
                    String className,
            @Schema(example = "7") long count) {
    }

    @Schema(description = "Clicks from one country")
    public record CountryCount(
            @Schema(description = "ISO 3166-1 alpha-2 code or 'unknown'", example = "DE") String country,
            @Schema(example = "7") long count) {
    }
}
