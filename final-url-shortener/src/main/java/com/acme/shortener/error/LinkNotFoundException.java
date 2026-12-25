package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** Unknown, deleted or another owner's link (existence is never revealed). */
public class LinkNotFoundException extends ShortenerException {

    public LinkNotFoundException() {
        super(HttpStatus.NOT_FOUND, "LINK_NOT_FOUND", "Link not found");
    }
}
