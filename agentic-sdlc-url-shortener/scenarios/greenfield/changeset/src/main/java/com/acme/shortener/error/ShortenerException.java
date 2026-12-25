package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/**
 * Base domain error. Each subtype maps to exactly one HTTP status and one
 * stable, machine-readable error code that clients may depend on.
 */
public class ShortenerException extends RuntimeException {

    private final HttpStatus status;
    private final String errorCode;

    protected ShortenerException(HttpStatus status, String errorCode, String message) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
    }

    public HttpStatus status() {
        return status;
    }

    public String errorCode() {
        return errorCode;
    }

    public static final class InvalidUrl extends ShortenerException {
        public InvalidUrl(String message) {
            super(HttpStatus.UNPROCESSABLE_CONTENT, "invalid_url", message);
        }
    }

    public static final class InvalidAlias extends ShortenerException {
        public InvalidAlias(String message) {
            super(HttpStatus.UNPROCESSABLE_CONTENT, "invalid_alias", message);
        }
    }

    public static final class AliasTaken extends ShortenerException {
        public AliasTaken(String alias) {
            super(HttpStatus.CONFLICT, "alias_taken", "Alias '" + alias + "' is already in use");
        }
    }

    public static final class NotFound extends ShortenerException {
        public NotFound(String code) {
            super(HttpStatus.NOT_FOUND, "not_found", "No active link with code '" + code + "'");
        }
    }

    public static final class CodeSpaceExhausted extends ShortenerException {
        public CodeSpaceExhausted() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "code_generation_failed", "Could not allocate a unique code; retry");
        }
    }

    public static final class Unauthorized extends ShortenerException {
        public Unauthorized() {
            super(HttpStatus.UNAUTHORIZED, "unauthorized", "Missing or invalid X-API-Key");
        }
    }

    public static final class RateLimited extends ShortenerException {
        private final long retryAfterSeconds;

        public RateLimited(long retryAfterSeconds) {
            super(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many requests");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
