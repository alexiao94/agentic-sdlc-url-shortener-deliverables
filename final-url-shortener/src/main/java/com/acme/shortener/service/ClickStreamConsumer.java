package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ClickEvent;
import com.acme.shortener.repository.ClickRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.NonTransientDataAccessException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes click events from the Redis Stream to PostgreSQL. Consumer group {@value #GROUP} (created if absent)
 * with one consumer name per instance. Every second it reads a batch with XREADGROUP and claims stale pending
 * entries of any consumer with XAUTOCLAIM, writes them in a transaction through the idempotent
 * {@link ClickRepository#insertBatch} and XACKs only after the commit (at-least-once delivery).
 */
@Service
public class ClickStreamConsumer implements SmartLifecycle {

    public static final String GROUP = "click-writers";

    static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    static final Duration CLAIM_MIN_IDLE = Duration.ofSeconds(60);

    /** XAUTOCLAIM is not wrapped by Spring Data Redis; one script call per claim round. */
    private static final RedisScript<List> AUTOCLAIM_SCRIPT = new DefaultRedisScript<>(
            "return redis.call('XAUTOCLAIM', KEYS[1], ARGV[1], ARGV[2], ARGV[3], '0-0', 'COUNT', ARGV[4])",
            List.class);

    private static final Logger log = LoggerFactory.getLogger(ClickStreamConsumer.class);

    private final StringRedisTemplate redis;
    private final ClickRepository repository;
    private final TransactionTemplate transaction;
    private final int batchSize;
    private final String consumerName;
    private final Counter written;
    private final Counter rejected;
    private final AtomicLong lagMillis = new AtomicLong();

    private volatile boolean running;
    private volatile boolean groupReady;
    private volatile CountDownLatch stopSignal = new CountDownLatch(1);
    private volatile Thread worker;

    public ClickStreamConsumer(StringRedisTemplate redis, ClickRepository repository,
            PlatformTransactionManager transactionManager, ShortenerProperties properties,
            MeterRegistry meterRegistry) {
        this.redis = redis;
        this.repository = repository;
        this.transaction = new TransactionTemplate(transactionManager);
        this.batchSize = properties.analytics().batchSize();
        this.consumerName = instanceName();
        this.written = Counter.builder("clicks.written")
                .description("Click events newly written to PostgreSQL").register(meterRegistry);
        this.rejected = Counter.builder("clicks.rejected")
                .description("Malformed or unwritable click events acknowledged without being written")
                .register(meterRegistry);
        Gauge.builder("analytics.lag.seconds", lagMillis, value -> value.get() / 1000.0)
                .description("Age of the oldest click event in the last written batch")
                .register(meterRegistry);
    }

    /** The consumer name of this instance (pod host name plus process id). */
    public String consumerName() {
        return consumerName;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        stopSignal = new CountDownLatch(1);
        worker = Thread.ofVirtual().name("click-consumer").start(this::runLoop);
    }

    @Override
    public void stop() {
        Thread thread;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            stopSignal.countDown();
            thread = worker;
        }
        if (thread != null) {
            try {
                thread.join(Duration.ofSeconds(10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE - 4096;
    }

    private void runLoop() {
        while (running) {
            boolean more = false;
            try {
                more = pollOnce();
            } catch (RuntimeException ex) {
                groupReady = false;
                log.warn("Consuming click events failed ({}); retrying", ex.getClass().getSimpleName());
            }
            if (!more) {
                try {
                    if (stopSignal.await(POLL_INTERVAL.toMillis(), TimeUnit.MILLISECONDS)) {
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * One round: a new batch and a claim of stale entries, each written and acknowledged.
     *
     * @return true when a full batch was read, so the next round should start immediately
     */
    boolean pollOnce() {
        ensureGroup();
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(GROUP, consumerName),
                StreamReadOptions.empty().count(batchSize),
                StreamOffset.create(ClickEventPublisher.STREAM, ReadOffset.lastConsumed()));
        List<Entry> entries = new ArrayList<>();
        if (records != null) {
            for (MapRecord<String, Object, Object> record : records) {
                entries.add(new Entry(record.getId().getValue(), record.getValue()));
            }
        }
        boolean full = entries.size() >= batchSize;
        entries.addAll(claimStale());
        if (entries.isEmpty()) {
            lagMillis.set(0);
            return false;
        }
        process(entries);
        return full;
    }

    private void ensureGroup() {
        if (groupReady) {
            return;
        }
        try {
            redis.opsForStream().createGroup(ClickEventPublisher.STREAM, ReadOffset.from("0"), GROUP);
        } catch (RuntimeException ex) {
            if (!hasMessage(ex, "BUSYGROUP")) {
                throw ex;
            }
        }
        groupReady = true;
    }

    private List<Entry> claimStale() {
        List<?> result = redis.execute(AUTOCLAIM_SCRIPT, List.of(ClickEventPublisher.STREAM), GROUP, consumerName,
                String.valueOf(CLAIM_MIN_IDLE.toMillis()), String.valueOf(batchSize));
        return parseAutoClaim(result);
    }

    /** Parses an XAUTOCLAIM reply: [next-cursor, [[id, [field, value, ...]], ...], [deleted ids]]. */
    static List<Entry> parseAutoClaim(List<?> result) {
        List<Entry> entries = new ArrayList<>();
        if (result == null || result.size() < 2 || !(result.get(1) instanceof List<?> claimed)) {
            return entries;
        }
        for (Object item : claimed) {
            if (!(item instanceof List<?> pair) || pair.size() < 2 || !(pair.get(1) instanceof List<?> kv)) {
                continue;
            }
            Map<String, String> fields = new HashMap<>();
            for (int i = 0; i + 1 < kv.size(); i += 2) {
                fields.put(text(kv.get(i)), text(kv.get(i + 1)));
            }
            entries.add(new Entry(text(pair.get(0)), fields));
        }
        return entries;
    }

    private void process(List<Entry> entries) {
        List<String> malformedIds = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        List<ClickEvent> events = new ArrayList<>();
        for (Entry entry : entries) {
            try {
                events.add(ClickEventPublisher.decode(entry.fields()));
                ids.add(entry.id());
            } catch (IllegalArgumentException ex) {
                malformedIds.add(entry.id());
            }
        }
        if (!malformedIds.isEmpty()) {
            rejected.increment(malformedIds.size());
            log.warn("Acknowledging {} malformed click events without writing them", malformedIds.size());
            acknowledge(malformedIds);
        }
        if (events.isEmpty()) {
            return;
        }
        try {
            write(events);
            acknowledge(ids);
        } catch (NonTransientDataAccessException ex) {
            if (events.size() == 1) {
                throw ex;
            }
            // Isolate a poison event so it cannot block the rest of the batch forever.
            log.warn("Writing a batch of click events failed ({}); writing them one by one",
                    ex.getClass().getSimpleName());
            for (int i = 0; i < events.size(); i++) {
                writeSingle(events.get(i), ids.get(i));
            }
        }
    }

    private void writeSingle(ClickEvent event, String id) {
        try {
            write(List.of(event));
        } catch (NonTransientDataAccessException ex) {
            rejected.increment();
            log.warn("Acknowledging an unwritable click event ({})", ex.getClass().getSimpleName());
        }
        acknowledge(List.of(id));
    }

    private void write(List<ClickEvent> events) throws DataAccessException {
        Integer inserted = transaction.execute(status -> repository.insertBatch(events));
        written.increment(inserted == null ? 0 : inserted);
        Instant oldest = events.stream().map(ClickEvent::occurredAt).min(Instant::compareTo).orElseThrow();
        lagMillis.set(Math.max(0, Duration.between(oldest, Instant.now()).toMillis()));
    }

    private void acknowledge(List<String> ids) {
        redis.opsForStream().acknowledge(ClickEventPublisher.STREAM, GROUP, ids.toArray(String[]::new));
    }

    private static boolean hasMessage(Throwable ex, String marker) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String text(Object value) {
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }

    private static String instanceName() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = "instance";
        }
        return host + "-" + ProcessHandle.current().pid();
    }

    /** One stream entry: its id and fields. */
    record Entry(String id, Map<?, ?> fields) {
    }
}
