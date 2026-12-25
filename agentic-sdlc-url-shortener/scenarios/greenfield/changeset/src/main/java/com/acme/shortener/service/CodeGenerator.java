package com.acme.shortener.service;

import java.security.SecureRandom;

import org.springframework.stereotype.Component;

/**
 * Random base62 codes. Random (not sequential) so links cannot be enumerated;
 * 62^7 is about 3.5e12, so collisions are rare and are resolved by retrying on
 * the database primary key rather than by a racy pre-check.
 */
@Component
public class CodeGenerator {

    static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private final SecureRandom random = new SecureRandom();

    public String next(int length) {
        if (length < 4) {
            throw new IllegalArgumentException("code length must be at least 4");
        }
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
