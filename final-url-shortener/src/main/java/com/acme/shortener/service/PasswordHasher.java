package com.acme.shortener.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * bcrypt hashing with a bounded number of concurrent operations. Never logs inputs or outputs.
 *
 * <p>Timers {@code password.hash.wait} (time waiting for a permit) and {@code password.hash.compute} (time in
 * bcrypt), tagged {@code op=verify|dummy|hash}, split the latency into queueing and CPU.
 */
@Component
public class PasswordHasher {

    public static final int MIN_COST = 12;

    public static final String WAIT_TIMER = "password.hash.wait";
    public static final String COMPUTE_TIMER = "password.hash.compute";

    private final BCryptPasswordEncoder encoder;
    private final Semaphore permits;
    private final int maxConcurrent;
    private final String dummyHash;
    private final MeterRegistry meterRegistry;

    /** Spring constructor; {@code configuredMaxConcurrent} of 0 (unset) means {@code max(2, cores)}. */
    @Autowired
    public PasswordHasher(@Value("${shortener.auth.bcrypt-cost:12}") int cost, MeterRegistry meterRegistry,
            @Value("${shortener.auth.bcrypt-max-concurrent:0}") int configuredMaxConcurrent) {
        this(cost, defaultConcurrency(configuredMaxConcurrent), meterRegistry);
    }

    public PasswordHasher(int cost) {
        this(cost, defaultConcurrency(0), new SimpleMeterRegistry());
    }

    public PasswordHasher(int cost, int maxConcurrent) {
        this(cost, maxConcurrent, new SimpleMeterRegistry());
    }

    public PasswordHasher(int cost, int maxConcurrent, MeterRegistry meterRegistry) {
        if (cost < MIN_COST) {
            throw new IllegalArgumentException("bcrypt cost must be at least " + MIN_COST);
        }
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be at least 1");
        }
        this.meterRegistry = meterRegistry;
        this.maxConcurrent = maxConcurrent;
        SecureRandom random = new SecureRandom();
        this.encoder = new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2B, cost, random);
        this.permits = new Semaphore(maxConcurrent, true);
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        this.dummyHash = encoder.encode(java.util.HexFormat.of().formatHex(secret));
    }

    /** The configured permit count when positive, otherwise the default {@code max(2, cores)}. */
    static int defaultConcurrency(int configured) {
        return configured > 0 ? configured : Math.max(2, Runtime.getRuntime().availableProcessors());
    }

    int maxConcurrent() {
        return maxConcurrent;
    }

    public String hash(String password) {
        long waitStart = System.nanoTime();
        permits.acquireUninterruptibly();
        long computeStart = System.nanoTime();
        record(WAIT_TIMER, "hash", computeStart - waitStart);
        try {
            return encoder.encode(password);
        } finally {
            record(COMPUTE_TIMER, "hash", System.nanoTime() - computeStart);
            permits.release();
        }
    }

    public boolean matches(String password, String hash) {
        if (password == null || hash == null) {
            return false;
        }
        long waitStart = System.nanoTime();
        permits.acquireUninterruptibly();
        long computeStart = System.nanoTime();
        record(WAIT_TIMER, "verify", computeStart - waitStart);
        try {
            return encoder.matches(password, hash);
        } finally {
            record(COMPUTE_TIMER, "verify", System.nanoTime() - computeStart);
            permits.release();
        }
    }

    /** Performs one bcrypt comparison against a dummy hash (timing equalisation); always false. */
    public boolean matchesDummy(String password) {
        long waitStart = System.nanoTime();
        permits.acquireUninterruptibly();
        long computeStart = System.nanoTime();
        record(WAIT_TIMER, "dummy", computeStart - waitStart);
        try {
            encoder.matches(password == null ? "" : password, dummyHash);
        } finally {
            record(COMPUTE_TIMER, "dummy", System.nanoTime() - computeStart);
            permits.release();
        }
        return false;
    }

    private void record(String name, String op, long nanos) {
        Timer.builder(name).tag("op", op).register(meterRegistry).record(nanos, TimeUnit.NANOSECONDS);
    }
}
