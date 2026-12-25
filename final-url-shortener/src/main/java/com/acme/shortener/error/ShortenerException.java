package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** Base of all domain errors; rendered as {"error":{"code","message"}} with the given status. */
public abstract class ShortenerException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    protected ShortenerException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
