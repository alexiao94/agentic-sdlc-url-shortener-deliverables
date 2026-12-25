package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** The requested alias collides with a reserved path. */
public class AliasReservedException extends ShortenerException {

    public AliasReservedException(String alias) {
        super(HttpStatus.BAD_REQUEST, "ALIAS_RESERVED", "Alias '" + alias + "' is reserved");
    }
}
