package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** The email address (compared case-insensitively) is already registered. */
public class EmailAlreadyRegisteredException extends ShortenerException {

    public EmailAlreadyRegisteredException() {
        super(HttpStatus.CONFLICT, "EMAIL_ALREADY_REGISTERED", "This email is already registered");
    }
}
