package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ClickDimensions;
import com.acme.shortener.domain.ClickEvent;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

/** REQ-12, NFR-5: the redirect-side offer never blocks; a full buffer drops and counts. */
class ClickEventPublisherTest {

    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private ClickEventPublisher publisher;

    @AfterEach
    void stop() {
        if (publisher != null) {
            publisher.stop();
        }
    }

    private static ClickEvent event() {
        return ClickEvent.of("abc1234", null, Instant.now(),
                new ClickDimensions("news.site.com", "mobile", "safari", "unknown", "a".repeat(64)));
    }

    private double counter(String name) {
        var counter = meters.find(name).counter();
        return counter == null ? 0 : counter.count();
    }

    private static void awaitTrue(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within %s", timeout).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    @Test
    void fullQueueDropsWithoutBlockingAndCountsClicksDropped() {
        // Not started: nothing drains the queue, as when Redis is down for a long time.
        publisher = new ClickEventPublisher(redis, 3, 1000, meters);

        assertThat(publisher.offer(event())).isTrue();
        assertThat(publisher.offer(event())).isTrue();
        assertThat(publisher.offer(event())).isTrue();

        long start = System.nanoTime();
        for (int i = 0; i < 1000; i++) {
            assertThat(publisher.offer(event())).isFalse();
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(elapsed).isLessThan(Duration.ofSeconds(1));
        assertThat(counter("clicks.dropped")).isEqualTo(1000);
        assertThat(publisher.bufferSize()).isEqualTo(3);
        assertThat(meters.find("clicks.buffer.size").gauge().value()).isEqualTo(3);
    }

    @Test
    void boundComesFromConfigurationWithDefault100000() {
        ShortenerProperties.Analytics defaults = new ShortenerProperties.Analytics(100_000, 1_000_000, 500);
        assertThat(defaults.bufferCapacity()).isEqualTo(100_000);

        ShortenerProperties properties = new ShortenerProperties("http://localhost", "secret", "pepper", null,
                new ShortenerProperties.RateLimit(60, 600, 300),
                new ShortenerProperties.Analytics(5, 1_000_000, 500),
                Duration.ofMinutes(10), List.of("api"), new ShortenerProperties.Geoip(null));
        publisher = new ClickEventPublisher(redis, properties, meters);

        for (int i = 0; i < 5; i++) {
            assertThat(publisher.offer(event())).isTrue();
        }
        assertThat(publisher.offer(event())).isFalse();
        assertThat(counter("clicks.dropped")).isEqualTo(1);
    }

    @Test
    void offerStaysNonBlockingWhileRedisFailsAndFailuresAreCounted() throws Exception {
        when(redis.opsForStream()).thenThrow(new RedisConnectionFailureException("simulated outage"));
        publisher = new ClickEventPublisher(redis, 10, 1000, meters);
        publisher.start();

        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            publisher.offer(event());
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));

        awaitTrue(Duration.ofSeconds(5), () -> counter("clicks.failed") >= 1);
        assertThat(counter("clicks.published")).isZero();
        // At most the 10 buffered events plus the one being retried survive; the rest are dropped.
        assertThat(counter("clicks.dropped")).isGreaterThanOrEqualTo(89);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void backgroundThreadPublishesQueuedEvents() throws Exception {
        StreamOperations stream = mock(StreamOperations.class);
        when(redis.opsForStream()).thenReturn(stream);
        when(stream.add(any(MapRecord.class), any(XAddOptions.class))).thenReturn(RecordId.autoGenerate());
        publisher = new ClickEventPublisher(redis, 10, 1000, meters);
        publisher.start();

        publisher.offer(event());
        publisher.offer(event());

        awaitTrue(Duration.ofSeconds(5), () -> counter("clicks.published") == 2);
        assertThat(publisher.bufferSize()).isZero();
        assertThat(counter("clicks.failed")).isZero();
    }

    @Test
    void encodedFieldsRoundTripAndContainOnlyCoarseData() {
        ClickEvent original = new ClickEvent(UUID.randomUUID(), "abc1234", 42L,
                Instant.parse("2025-03-10T10:00:00Z"),
                new ClickDimensions("news.site.com", "mobile", "safari", "US", "b".repeat(64)), "b".repeat(64));

        Map<String, String> fields = ClickEventPublisher.encode(original);

        assertThat(fields).containsOnlyKeys("eventId", "code", "linkId", "occurredAt", "referrerDomain",
                "deviceClass", "browserClass", "country", "visitorHash");
        assertThat(ClickEventPublisher.decode(fields)).isEqualTo(original);
    }
}
