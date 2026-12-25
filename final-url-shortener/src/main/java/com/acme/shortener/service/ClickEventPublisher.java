package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ClickDimensions;
import com.acme.shortener.domain.ClickEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Decouples redirects from analytics. {@link #offer} puts a click into a bounded in-memory queue and never
 * blocks; when the queue is full the click is dropped and counted in {@code clicks_dropped_total}. A
 * background virtual thread XADDs queued clicks to the stream {@value #STREAM} with {@code MAXLEN ~}, backing
 * off exponentially while Redis is unavailable. On shutdown it drains the queue for a bounded time.
 * Logs never contain click data; Redis failures are logged by exception type only.
 */
@Service
public class ClickEventPublisher implements SmartLifecycle {

    public static final String STREAM = "clicks";

    static final String F_EVENT_ID = "eventId";
    static final String F_CODE = "code";
    static final String F_LINK_ID = "linkId";
    static final String F_OCCURRED_AT = "occurredAt";
    static final String F_REFERRER = "referrerDomain";
    static final String F_DEVICE = "deviceClass";
    static final String F_BROWSER = "browserClass";
    static final String F_COUNTRY = "country";
    static final String F_VISITOR = "visitorHash";

    static final Duration INITIAL_BACKOFF = Duration.ofMillis(100);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(5);
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(ClickEventPublisher.class);

    private final StringRedisTemplate redis;
    private final BlockingQueue<ClickEvent> queue;
    private final long streamMaxLen;
    private final Counter published;
    private final Counter failed;
    private final Counter dropped;

    private volatile boolean running;
    private volatile Thread worker;

    @Autowired
    public ClickEventPublisher(StringRedisTemplate redis, ShortenerProperties properties, MeterRegistry meterRegistry) {
        this(redis, properties.analytics().bufferCapacity(), properties.analytics().streamMaxLen(), meterRegistry);
    }

    public ClickEventPublisher(StringRedisTemplate redis, int bufferCapacity, long streamMaxLen,
            MeterRegistry meterRegistry) {
        if (bufferCapacity <= 0) {
            throw new IllegalArgumentException("bufferCapacity must be positive");
        }
        this.redis = redis;
        this.queue = new ArrayBlockingQueue<>(bufferCapacity);
        this.streamMaxLen = streamMaxLen;
        this.published = Counter.builder("clicks.published")
                .description("Click events appended to the Redis Stream").register(meterRegistry);
        this.failed = Counter.builder("clicks.failed")
                .description("Failed attempts to append a click event to the Redis Stream").register(meterRegistry);
        this.dropped = Counter.builder("clicks.dropped")
                .description("Click events dropped because the in-memory buffer was full").register(meterRegistry);
        Gauge.builder("clicks.buffer.size", queue, BlockingQueue::size)
                .description("Click events waiting in the in-memory buffer").register(meterRegistry);
    }

    /**
     * Queues a click without blocking.
     *
     * @return false when the buffer is full and the click was dropped
     */
    public boolean offer(ClickEvent event) {
        Objects.requireNonNull(event, "event");
        if (queue.offer(event)) {
            return true;
        }
        dropped.increment();
        return false;
    }

    /** Number of clicks waiting to be published. */
    public int bufferSize() {
        return queue.size();
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        worker = Thread.ofVirtual().name("click-publisher").start(this::runLoop);
    }

    @Override
    public void stop() {
        Thread thread;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            thread = worker;
        }
        if (thread != null) {
            try {
                if (!thread.join(DRAIN_TIMEOUT.plusSeconds(1))) {
                    thread.interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                thread.interrupt();
            }
        }
        if (!queue.isEmpty()) {
            log.warn("Click publisher stopped with {} unpublished click events", queue.size());
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stops after the web server (which stops in a higher phase), so in-flight redirects can still offer. */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE - 4096;
    }

    private void runLoop() {
        Duration backoff = INITIAL_BACKOFF;
        long drainDeadline = Long.MAX_VALUE;
        ClickEvent pending = null;
        while (true) {
            if (!running && drainDeadline == Long.MAX_VALUE) {
                drainDeadline = System.nanoTime() + DRAIN_TIMEOUT.toNanos();
            }
            if (!running && (System.nanoTime() > drainDeadline || (pending == null && queue.isEmpty()))) {
                return;
            }
            try {
                if (pending == null) {
                    pending = queue.poll(200, TimeUnit.MILLISECONDS);
                    if (pending == null) {
                        continue;
                    }
                }
                if (publish(pending)) {
                    pending = null;
                    backoff = INITIAL_BACKOFF;
                } else {
                    sleep(running ? backoff : INITIAL_BACKOFF);
                    backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean publish(ClickEvent event) {
        try {
            MapRecord<String, String, String> record = StreamRecords.newRecord().in(STREAM).ofMap(encode(event));
            redis.opsForStream().add(record, XAddOptions.maxlen(streamMaxLen).approximateTrimming(true));
            published.increment();
            return true;
        } catch (RuntimeException ex) {
            failed.increment();
            log.warn("Publishing a click event failed ({}); retrying with backoff", ex.getClass().getSimpleName());
            return false;
        }
    }

    private static void sleep(Duration duration) throws InterruptedException {
        Thread.sleep(duration.toMillis());
    }

    /** Stream fields of a click event (all strings; an unknown link id is an empty string). */
    static Map<String, String> encode(ClickEvent event) {
        ClickDimensions d = event.dimensions();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(F_EVENT_ID, event.eventId().toString());
        fields.put(F_CODE, event.code());
        fields.put(F_LINK_ID, event.linkId() == null ? "" : event.linkId().toString());
        fields.put(F_OCCURRED_AT, event.occurredAt().toString());
        fields.put(F_REFERRER, d.referrerDomain());
        fields.put(F_DEVICE, d.deviceClass());
        fields.put(F_BROWSER, d.browserClass());
        fields.put(F_COUNTRY, d.country());
        fields.put(F_VISITOR, event.visitorHash());
        return fields;
    }

    /**
     * Parses stream fields back into a click event.
     *
     * @throws IllegalArgumentException when a field is missing or malformed
     */
    static ClickEvent decode(Map<?, ?> fields) {
        try {
            String linkId = field(fields, F_LINK_ID);
            String visitorHash = field(fields, F_VISITOR);
            ClickDimensions dimensions = new ClickDimensions(field(fields, F_REFERRER), field(fields, F_DEVICE),
                    field(fields, F_BROWSER), field(fields, F_COUNTRY), visitorHash);
            return new ClickEvent(
                    UUID.fromString(field(fields, F_EVENT_ID)),
                    field(fields, F_CODE),
                    linkId.isEmpty() ? null : Long.valueOf(linkId),
                    Instant.parse(field(fields, F_OCCURRED_AT)),
                    dimensions,
                    visitorHash);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Malformed click event", ex);
        }
    }

    private static String field(Map<?, ?> fields, String name) {
        Object value = fields.get(name);
        if (value == null) {
            throw new IllegalArgumentException("Missing field " + name);
        }
        return value.toString();
    }
}
