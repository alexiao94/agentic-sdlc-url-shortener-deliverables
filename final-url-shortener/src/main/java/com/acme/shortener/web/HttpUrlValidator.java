package com.acme.shortener.web;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Validates {@link HttpUrl}: absolute, hierarchical http/https URL with a host, at most 2048 chars. */
public class HttpUrlValidator implements ConstraintValidator<HttpUrl, String> {

    public static final int MAX_LENGTH = 2048;

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        return value == null || isHttpUrl(value);
    }

    static boolean isHttpUrl(String value) {
        if (value.isEmpty() || value.length() > MAX_LENGTH) {
            return false;
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException ex) {
            return false;
        }
        if (!uri.isAbsolute() || uri.isOpaque()) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return false;
        }
        // Matches the schema check (^https?://) and requires a real host.
        if (!value.regionMatches(true, scheme.length(), "://", 0, 3)) {
            return false;
        }
        String host = uri.getHost();
        return host != null && !host.isEmpty();
    }
}
