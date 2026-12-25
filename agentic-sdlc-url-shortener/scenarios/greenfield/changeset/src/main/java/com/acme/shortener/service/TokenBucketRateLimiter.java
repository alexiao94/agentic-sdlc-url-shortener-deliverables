package com.acme.shortener.service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import com.acme.shortener.error.ShortenerException.RateLimited;

/**
 * Per-key token bucket. State is per process: with N replicas the effective
 * limit is N x rate. That is an accepted prototype trade-off; a shared store
 * (e.g. Redis) can replace this class behind the same {@link #acquire} call.
 */
public final class TokenBucketRateLimiter {

    private final double tokensPerNano;
    private final double capacity;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(int perMinute, int burst, LongSupplier nanoClock) {
        this.tokensPerNano = perMinute / 60e9;
        this.capacity = burst;
        this.nanoClock = nanoClock;
    }

    public TokenBucketRateLimiter(int perMinute) {
        this(perMinute, perMinute, System::nanoTime);
    }

    /** Consumes one token for {@code key} or throws {@link RateLimited}. */
    public void acquire(String key) {
        if (tokensPerNano <= 0) {
            return; // limiting disabled
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(capacity, nanoClock.getAsLong()));
        synchronized (bucket) {
            long now = nanoClock.getAsLong();
            bucket.tokens = Math.min(capacity, bucket.tokens + (now - bucket.updatedNanos) * tokensPerNano);
            bucket.updatedNanos = now;
            if (bucket.tokens >= 1) {
                bucket.tokens -= 1;
                return;
            }
            long retryAfterSeconds = (long) Math.ceil((1 - bucket.tokens) / tokensPerNano / 1e9);
            throw new RateLimited(Math.max(1, retryAfterSeconds));
        }
    }

    private static final class Bucket {
        double tokens;
        long updatedNanos;

        Bucket(double tokens, long updatedNanos) {
            this.tokens = tokens;
            this.updatedNanos = updatedNanos;
        }
    }
}
