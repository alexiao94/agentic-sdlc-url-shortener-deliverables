package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** The caller is authenticated but its role does not allow the operation. */
public class ForbiddenException extends ShortenerException {

    public ForbiddenException() {
        this("Access denied");
    }

    public ForbiddenException(String message) {
        super(HttpStatus.FORBIDDEN, "FORBIDDEN", message);
    }
}
