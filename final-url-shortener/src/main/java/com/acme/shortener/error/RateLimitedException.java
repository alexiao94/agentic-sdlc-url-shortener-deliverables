package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** Too many requests; carries the number of seconds for the Retry-After header. */
public class RateLimitedException extends ShortenerException {

    private final long retryAfterSeconds;

    public RateLimitedException(long retryAfterSeconds) {
        super(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Rate limit exceeded, retry later");
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
