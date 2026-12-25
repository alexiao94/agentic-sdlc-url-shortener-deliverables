package com.acme.shortener.service;

import java.security.SecureRandom;
import org.springframework.stereotype.Component;

/** Generates 7-character base62 short codes from a shared {@link SecureRandom}. */
@Component
public class CodeGenerator {

    public static final int CODE_LENGTH = 7;
    static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A new random code matching {@code ^[A-Za-z0-9]{7}$}. Uniqueness is enforced by the database. */
    public String generate() {
        char[] code = new char[CODE_LENGTH];
        for (int i = 0; i < CODE_LENGTH; i++) {
            code[i] = ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length()));
        }
        return new String(code);
    }
}
