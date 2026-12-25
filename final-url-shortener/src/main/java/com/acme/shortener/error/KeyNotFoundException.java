package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** Unknown API key id. */
public class KeyNotFoundException extends ShortenerException {

    public KeyNotFoundException() {
        super(HttpStatus.NOT_FOUND, "KEY_NOT_FOUND", "API key not found");
    }
}
