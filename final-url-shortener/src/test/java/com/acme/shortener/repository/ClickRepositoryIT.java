package com.acme.shortener.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.ClickDimensions;
import com.acme.shortener.domain.ClickEvent;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ClickEventPublisher;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** REQ-7, REQ-8, NFR-4: idempotent click insertion and aggregation, also under stream redelivery. */
class ClickRepositoryIT extends AbstractIntegrationTest {

    private static final Instant DAY1 = Instant.parse("2025-03-10T23:59:59Z");
    private static final Instant DAY2 = Instant.parse("2025-03-11T00:00:00Z");

    @Autowired
    ClickRepository repository;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    private String code;
    private long linkId;

    @BeforeEach
    void createLink() {
        long ownerId = apiKeyService.create("click-repo-owner", Role.CLIENT).key().id();
        code = "c-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        linkId = jdbc.queryForObject("INSERT INTO links (code, target_url, owner_key_id, custom_alias) "
                + "VALUES (?, 'https://example.com/', ?, true) RETURNING id", Long.class, code, ownerId);
    }

    private ClickEvent event(Instant at, String referrer, String device) {
        return ClickEvent.of(code, null, at, new ClickDimensions(referrer, device, "chrome", "DE", "f".repeat(64)));
    }

    private long stat(LocalDate day, String dimension, String value) {
        Long count = jdbc.queryForObject("SELECT COALESCE(SUM(count), 0) FROM click_daily_stats "
                + "WHERE link_id = ? AND day = ? AND dimension = ? AND value = ?", Long.class,
                linkId, day, dimension, value);
        return count == null ? 0 : count;
    }

    private long clickRows() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM click_events WHERE link_id = ?", Long.class, linkId);
        return count == null ? 0 : count;
    }

    private static void awaitTrue(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within %s", timeout).isLessThan(deadline);
            Thread.sleep(100);
        }
    }

    @Test
    void consumingTheSameEventsTwiceCountsThemOnce() {
        List<ClickEvent> events = List.of(
                event(DAY1, "news.site.com", "mobile"),
                event(DAY1, "unknown", "desktop"),
                event(DAY2, "news.site.com", "mobile"));

        assertThat(repository.insertBatch(events)).isEqualTo(3);
        assertThat(repository.insertBatch(events)).isZero();
        // A redelivered batch overlapping new events only counts the new ones.
        ClickEvent fresh = event(DAY2, "other.example", "tablet");
        assertThat(repository.insertBatch(List.of(events.get(2), fresh))).isEqualTo(1);

        LocalDate d1 = LocalDate.of(2025, 3, 10);
        LocalDate d2 = LocalDate.of(2025, 3, 11);
        assertThat(clickRows()).isEqualTo(4);
        assertThat(stat(d1, "total", "total")).isEqualTo(2);
        assertThat(stat(d2, "total", "total")).isEqualTo(2);
        assertThat(stat(d1, "referrer", "news.site.com")).isEqualTo(1);
        assertThat(stat(d1, "referrer", "unknown")).isEqualTo(1);
        assertThat(stat(d1, "device", "mobile")).isEqualTo(1);
        assertThat(stat(d1, "device", "desktop")).isEqualTo(1);
        assertThat(stat(d2, "device", "tablet")).isEqualTo(1);
        assertThat(stat(d2, "browser", "chrome")).isEqualTo(2);
        assertThat(stat(d2, "country", "DE")).isEqualTo(2);
    }

    @Test
    void duplicatesWithinOneBatchAndUnknownCodesAreSkipped() {
        ClickEvent once = event(DAY1, "news.site.com", "mobile");
        ClickEvent unknownCode = ClickEvent.of("no-such-link-" + UUID.randomUUID().toString().substring(0, 8),
                null, DAY1, new ClickDimensions("unknown", "bot", "other", "unknown", "f".repeat(64)));

        assertThat(repository.insertBatch(List.of(once, once, unknownCode))).isEqualTo(1);

        assertThat(clickRows()).isEqualTo(1);
        assertThat(stat(LocalDate.of(2025, 3, 10), "total", "total")).isEqualTo(1);
    }

    @Test
    void redeliveredStreamEntriesAreCountedOnceByTheConsumer() throws Exception {
        ClickEvent event = event(Instant.now(), "news.site.com", "mobile");
        Map<String, String> fields = Map.of(
                "eventId", event.eventId().toString(),
                "code", event.code(),
                "linkId", String.valueOf(linkId),
                "occurredAt", event.occurredAt().toString(),
                "referrerDomain", "news.site.com",
                "deviceClass", "mobile",
                "browserClass", "chrome",
                "country", "DE",
                "visitorHash", event.visitorHash());
        // At-least-once delivery: the same event appears twice in the stream.
        redis.opsForStream().add(StreamRecords.newRecord().in(ClickEventPublisher.STREAM).ofMap(fields));
        redis.opsForStream().add(StreamRecords.newRecord().in(ClickEventPublisher.STREAM).ofMap(fields));

        awaitTrue(Duration.ofSeconds(60), () -> clickRows() == 1);
        // Give the consumer time to process the duplicate as well.
        Thread.sleep(2_500);

        LocalDate today = LocalDate.ofInstant(event.occurredAt(), java.time.ZoneOffset.UTC);
        assertThat(clickRows()).isEqualTo(1);
        assertThat(stat(today, "total", "total")).isEqualTo(1);
        assertThat(stat(today, "device", "mobile")).isEqualTo(1);
    }
}
