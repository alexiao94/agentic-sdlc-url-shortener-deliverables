package com.acme.shortener.domain;

import java.time.Instant;
import java.util.List;

/** Aggregated click analytics for one link. */
public record LinkStats(
        String code,
        long totalClicks,
        long uniqueVisitors,
        Instant lastClickedAt,
        List<DailyClicks> clicksByDay,
        List<ReferrerClicks> topReferrers,
        List<CampaignClicks> campaigns) {

    public record DailyClicks(String day, long clicks) {
    }

    public record ReferrerClicks(String referrer, long clicks) {
    }

    /** Clicks per (source, medium, campaign); "(none)" marks clicks without UTM parameters. */
    public record CampaignClicks(String source, String medium, String campaign, long clicks) {
    }
}
