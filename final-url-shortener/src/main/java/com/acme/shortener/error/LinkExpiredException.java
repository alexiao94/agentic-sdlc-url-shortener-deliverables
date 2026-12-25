package com.acme.shortener.error;

import org.springframework.http.HttpStatus;

/** The link exists but its expiry time has passed. */
public class LinkExpiredException extends ShortenerException {

    public LinkExpiredException() {
        super(HttpStatus.GONE, "LINK_EXPIRED", "Link has expired");
    }
}
