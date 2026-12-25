package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.acme.shortener.domain.Link;
import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.repository.AnalyticsRepository;
import com.acme.shortener.repository.AnalyticsRepository.StatRow;
import com.acme.shortener.repository.LinkRepository;
import com.acme.shortener.service.AnalyticsService.InvalidRangeException;
import com.acme.shortener.web.AnalyticsResponse;
import com.acme.shortener.web.AnalyticsResponse.ClassCount;
import com.acme.shortener.web.AnalyticsResponse.DailyCount;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** REQ-8: analytics range defaults, range validation, ownership and response building. */
class AnalyticsServiceTest {

    private static final long OWNER = 42L;
    // 23:30 in UTC on 2025-03-10; already 2025-03-11 in Tokyo, which must not matter.
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2025-03-10T23:30:00Z"), ZoneId.of("Asia/Tokyo"));

    private LinkRepository linkRepository;
    private AnalyticsRepository analyticsRepository;
    private AnalyticsService service;

    @BeforeEach
    void setUp() {
        linkRepository = mock(LinkRepository.class);
        analyticsRepository = mock(AnalyticsRepository.class);
        service = new AnalyticsService(linkRepository, analyticsRepository, CLOCK);
    }

    private static Link link() {
        return new Link(7L, "aB3dE5f", "https://example.com", OWNER, false, null, Instant.now(), null);
    }

    @Test
    void defaultRangeIsLast30UtcDaysEndingToday() {
        AnalyticsService.DateRange range = service.resolveRange(null, null);

        assertThat(range.to()).isEqualTo(LocalDate.of(2025, 3, 10));
        assertThat(range.from()).isEqualTo(LocalDate.of(2025, 2, 9));
    }

    @Test
    void defaultRangeIsQueriedAndDailyHas30Entries() {
        when(linkRepository.findOwnedByCode("aB3dE5f", OWNER)).thenReturn(Optional.of(link()));
        when(analyticsRepository.aggregate(7L, LocalDate.of(2025, 2, 9), LocalDate.of(2025, 3, 10)))
                .thenReturn(List.of());

        AnalyticsResponse response = service.analytics("aB3dE5f", OWNER, null, null);

        verify(analyticsRepository).aggregate(7L, LocalDate.of(2025, 2, 9), LocalDate.of(2025, 3, 10));
        assertThat(response.total()).isZero();
        assertThat(response.daily()).hasSize(30);
        assertThat(response.daily().getFirst().date()).isEqualTo(LocalDate.of(2025, 2, 9));
        assertThat(response.daily().getLast().date()).isEqualTo(LocalDate.of(2025, 3, 10));
        assertThat(response.daily()).allMatch(day -> day.count() == 0);
    }

    @Test
    void onlyToGiven_fromDefaultsTo29DaysBefore() {
        AnalyticsService.DateRange range = service.resolveRange(null, LocalDate.of(2025, 1, 31));
        assertThat(range.from()).isEqualTo(LocalDate.of(2025, 1, 2));
    }

    @Test
    void fromAfterToIsRejected() {
        assertThatThrownBy(() -> service.resolveRange(LocalDate.of(2025, 3, 2), LocalDate.of(2025, 3, 1)))
                .isInstanceOf(InvalidRangeException.class)
                .satisfies(ex -> {
                    InvalidRangeException invalid = (InvalidRangeException) ex;
                    assertThat(invalid.getStatus().value()).isEqualTo(400);
                    assertThat(invalid.getCode()).isEqualTo("VALIDATION_FAILED");
                });
    }

    @Test
    void rangeOf365DaysIsAcceptedAnd366IsRejected() {
        LocalDate from = LocalDate.of(2024, 1, 1);
        assertThat(service.resolveRange(from, from.plusDays(364)).to()).isEqualTo(from.plusDays(364));
        assertThatThrownBy(() -> service.resolveRange(from, from.plusDays(365)))
                .isInstanceOf(InvalidRangeException.class)
                .hasMessageContaining("365");
    }

    @Test
    void invalidRangeIsRejectedBeforeAnyQuery() {
        assertThatThrownBy(() -> service.analytics("aB3dE5f", OWNER, LocalDate.of(2025, 3, 2),
                LocalDate.of(2025, 3, 1))).isInstanceOf(InvalidRangeException.class);
        verify(linkRepository, never()).findOwnedByCode(any(), anyLong());
        verify(analyticsRepository, never()).aggregate(anyLong(), any(), any());
    }

    @Test
    void foreignOrUnknownLinkThrowsLinkNotFound() {
        when(linkRepository.findOwnedByCode("aB3dE5f", 99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.analytics("aB3dE5f", 99L, null, null))
                .isInstanceOf(LinkNotFoundException.class);
        verify(analyticsRepository, never()).aggregate(anyLong(), any(), any());
    }

    @Test
    void buildsTotalsDailySeriesAndSortedBreakdowns() {
        LocalDate d1 = LocalDate.of(2025, 3, 1);
        LocalDate d2 = LocalDate.of(2025, 3, 2);
        List<StatRow> rows = List.of(
                new StatRow("total", "total", null, 8),
                new StatRow("total", null, d1, 3),
                new StatRow("total", null, d2, 5),
                new StatRow("device", "desktop", null, 3),
                new StatRow("device", "mobile", null, 5),
                new StatRow("device", null, d1, 3),
                new StatRow("browser", "chrome", null, 8),
                new StatRow("referrer", "unknown", null, 2),
                new StatRow("referrer", "news.site.com", null, 6),
                new StatRow("country", "DE", null, 4),
                new StatRow("country", "US", null, 4));

        AnalyticsResponse response = AnalyticsService.build(
                new AnalyticsService.DateRange(d1, LocalDate.of(2025, 3, 3)), rows);

        assertThat(response.total()).isEqualTo(8);
        assertThat(response.daily()).containsExactly(
                new DailyCount(d1, 3), new DailyCount(d2, 5), new DailyCount(LocalDate.of(2025, 3, 3), 0));
        assertThat(response.devices()).containsExactly(new ClassCount("mobile", 5), new ClassCount("desktop", 3));
        assertThat(response.browsers()).containsExactly(new ClassCount("chrome", 8));
        assertThat(response.referrers()).extracting(AnalyticsResponse.ReferrerCount::domain)
                .containsExactly("news.site.com", "unknown");
        assertThat(response.countries()).extracting(AnalyticsResponse.CountryCount::country)
                .containsExactly("DE", "US");
    }

    @Test
    void fiveMobileClicksOnOneDayAddFiveToTotalDayAndMobile() {
        LocalDate day = LocalDate.of(2025, 3, 5);
        AnalyticsService.DateRange range = new AnalyticsService.DateRange(day, day);
        AnalyticsResponse before = AnalyticsService.build(range, List.of(
                new StatRow("total", "total", null, 2), new StatRow("total", null, day, 2),
                new StatRow("device", "mobile", null, 1), new StatRow("device", "desktop", null, 1)));
        AnalyticsResponse after = AnalyticsService.build(range, List.of(
                new StatRow("total", "total", null, 7), new StatRow("total", null, day, 7),
                new StatRow("device", "mobile", null, 6), new StatRow("device", "desktop", null, 1)));

        assertThat(after.total() - before.total()).isEqualTo(5);
        assertThat(after.daily().getFirst().count() - before.daily().getFirst().count()).isEqualTo(5);
        long mobileBefore = before.devices().stream().filter(c -> c.className().equals("mobile")).findFirst()
                .orElseThrow().count();
        long mobileAfter = after.devices().stream().filter(c -> c.className().equals("mobile")).findFirst()
                .orElseThrow().count();
        assertThat(mobileAfter - mobileBefore).isEqualTo(5);
    }
}
