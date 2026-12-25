package com.acme.shortener.service;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Campaign;
import com.acme.shortener.repository.LinkRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Writes click events off the redirect path. A slow or failing analytics
 * write must never delay or break a redirect, so writes go to a bounded
 * queue; under overload, events are dropped and counted rather than
 * applying back-pressure to users. Trade-off: up to queue-size events can be
 * lost on a crash; a durable log (e.g. Kafka) removes that in production.
 */
@Component
public class ClickRecorder {

    private static final Logger log = LoggerFactory.getLogger(ClickRecorder.class);

    private final LinkRepository repository;
    private final ClickAnonymizer anonymizer;
    private final Clock clock;
    private final ExecutorService executor;
    private final AtomicLong dropped = new AtomicLong();

    public ClickRecorder(LinkRepository repository, ShortenerProperties props, Clock clock) {
        this.repository = repository;
        this.anonymizer = new ClickAnonymizer(props.analyticsSecret());
        this.clock = clock;
        this.executor = props.asyncAnalytics()
                ? new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(10_000),
                        Thread.ofVirtual().name("click-writer-", 0).factory(), new ThreadPoolExecutor.AbortPolicy())
                : null;
    }

    public void record(String code, String ip, String userAgent, String referer) {
        record(code, ip, userAgent, referer, Campaign.NONE);
    }

    public void record(String code, String ip, String userAgent, String referer, Campaign campaign) {
        Instant now = clock.instant();
        Runnable write = () -> {
            try {
                repository.recordClick(code, now, ClickAnonymizer.referrerHost(referer),
                        anonymizer.visitorId(ip, userAgent, now), campaign);
            } catch (RuntimeException e) {
                log.error("click_record_failed code={}", code, e);
            }
        };
        if (executor == null) {
            write.run();
            return;
        }
        try {
            executor.execute(write);
        } catch (RejectedExecutionException e) {
            long total = dropped.incrementAndGet();
            log.warn("click_dropped code={} dropped_total={}", code, total);
        }
    }

    public long droppedCount() {
        return dropped.get();
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        if (executor != null) {
            executor.shutdown();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
