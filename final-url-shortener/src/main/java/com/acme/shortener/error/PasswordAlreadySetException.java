package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** A set-password link was requested for an account that already has a password. */
public class PasswordAlreadySetException extends ShortenerException {

    public PasswordAlreadySetException() {
        super(HttpStatus.CONFLICT, "PASSWORD_ALREADY_SET", "The account already has a password");
    }
}
