package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** The requested alias is already used by a link, including deleted or expired ones. */
public class AliasTakenException extends ShortenerException {

    public AliasTakenException(String alias) {
        super(HttpStatus.CONFLICT, "ALIAS_TAKEN", "Alias '" + alias + "' is already taken");
    }
}
