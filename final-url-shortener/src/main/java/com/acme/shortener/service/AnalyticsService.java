package com.acme.shortener.service;

import com.acme.shortener.domain.Link;
import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.error.ShortenerException;
import com.acme.shortener.repository.AnalyticsRepository;
import com.acme.shortener.repository.AnalyticsRepository.StatRow;
import com.acme.shortener.repository.LinkRepository;
import com.acme.shortener.web.AnalyticsResponse;
import com.acme.shortener.web.AnalyticsResponse.ClassCount;
import com.acme.shortener.web.AnalyticsResponse.CountryCount;
import com.acme.shortener.web.AnalyticsResponse.DailyCount;
import com.acme.shortener.web.AnalyticsResponse.ReferrerCount;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Aggregated analytics of a caller's link from click_daily_stats. Days are UTC. */
@Service
public class AnalyticsService {

    static final int DEFAULT_RANGE_DAYS = 30;
    static final int MAX_RANGE_DAYS = 365;

    private static final String TOTAL = "total";

    private final LinkRepository linkRepository;
    private final AnalyticsRepository analyticsRepository;
    private final Clock clock;

    @Autowired
    public AnalyticsService(LinkRepository linkRepository, AnalyticsRepository analyticsRepository,
            ObjectProvider<Clock> clock) {
        this(linkRepository, analyticsRepository, clock.getIfAvailable(Clock::systemUTC));
    }

    AnalyticsService(LinkRepository linkRepository, AnalyticsRepository analyticsRepository, Clock clock) {
        this.linkRepository = linkRepository;
        this.analyticsRepository = analyticsRepository;
        this.clock = clock;
    }

    /**
     * Analytics of the caller's link over the inclusive range [from, to].
     *
     * @throws InvalidRangeException when from > to or the range spans more than {@value #MAX_RANGE_DAYS} days
     * @throws LinkNotFoundException when the link is unknown, deleted or owned by another key
     */
    public AnalyticsResponse analytics(String code, long ownerKeyId, LocalDate from, LocalDate to) {
        DateRange range = resolveRange(from, to);
        Link link = linkRepository.findOwnedByCode(code, ownerKeyId).orElseThrow(LinkNotFoundException::new);
        List<StatRow> rows = analyticsRepository.aggregate(link.id(), range.from(), range.to());
        return build(range, rows);
    }

    /** Applies the defaults (last 30 UTC days ending today) and validates the range. */
    DateRange resolveRange(LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        LocalDate end = to != null ? to : today;
        LocalDate start = from != null ? from : end.minusDays(DEFAULT_RANGE_DAYS - 1L);
        if (start.isAfter(end)) {
            throw new InvalidRangeException("'from' must not be after 'to'");
        }
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days > MAX_RANGE_DAYS) {
            throw new InvalidRangeException("The range must not exceed " + MAX_RANGE_DAYS + " days");
        }
        return new DateRange(start, end);
    }

    static AnalyticsResponse build(DateRange range, List<StatRow> rows) {
        Map<LocalDate, Long> perDay = new HashMap<>();
        Map<String, Map<String, Long>> perValue = new HashMap<>();
        long total = 0;
        for (StatRow row : rows) {
            if (row.day() == null && row.value() != null) {
                if (TOTAL.equals(row.dimension())) {
                    total += row.count();
                } else {
                    perValue.computeIfAbsent(row.dimension(), d -> new HashMap<>())
                            .merge(row.value(), row.count(), Long::sum);
                }
            } else if (row.day() != null && TOTAL.equals(row.dimension())) {
                perDay.merge(row.day(), row.count(), Long::sum);
            }
        }
        List<DailyCount> daily = new ArrayList<>();
        for (LocalDate day = range.from(); !day.isAfter(range.to()); day = day.plusDays(1)) {
            daily.add(new DailyCount(day, perDay.getOrDefault(day, 0L)));
        }
        return new AnalyticsResponse(total, daily,
                breakdown(perValue.get("referrer"), ReferrerCount::new),
                breakdown(perValue.get("device"), ClassCount::new),
                breakdown(perValue.get("browser"), ClassCount::new),
                breakdown(perValue.get("country"), CountryCount::new));
    }

    private static <T> List<T> breakdown(Map<String, Long> counts, BiFunction<String, Long, T> factory) {
        if (counts == null) {
            return List.of();
        }
        return counts.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Long>>comparingLong(Map.Entry::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .map(entry -> factory.apply(entry.getKey(), entry.getValue()))
                .toList();
    }

    /** An inclusive UTC day range. */
    public record DateRange(LocalDate from, LocalDate to) {
    }

    /** An invalid analytics range: 400 VALIDATION_FAILED. */
    public static class InvalidRangeException extends ShortenerException {

        public InvalidRangeException(String message) {
            super(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
        }
    }
}
