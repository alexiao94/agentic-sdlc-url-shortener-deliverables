package com.acme.shortener.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Password rules: at least 12 characters, at most 72 UTF-8 bytes (the bcrypt limit; nothing is
 * truncated silently), not a common password and not equal to the e-mail address. Returns one
 * user-facing message per violation. Pure logic; never logs or echoes the password.
 */
@Component
public class PasswordPolicy {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_BYTES = 72;
    static final String COMMON_PASSWORDS_RESOURCE = "passwords/common-passwords.txt";

    private final Set<String> common;

    public PasswordPolicy() {
        this.common = Collections.unmodifiableSet(load());
    }

    /** Returns the violation messages; an empty list means the password is acceptable. */
    public List<String> validate(String password, String email) {
        List<String> violations = new ArrayList<>();
        if (password == null || password.codePointCount(0, password.length()) < MIN_LENGTH) {
            violations.add("The password must have at least " + MIN_LENGTH + " characters.");
        }
        if (password == null) {
            return violations;
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            violations.add("The password must not be longer than " + MAX_BYTES + " bytes in UTF-8.");
        }
        if (common.contains(password.toLowerCase(Locale.ROOT))) {
            violations.add("This password is too common. Choose a different one.");
        }
        if (email != null && !email.isBlank() && password.equalsIgnoreCase(email.trim())) {
            violations.add("The password must not be the same as the e-mail address.");
        }
        return violations;
    }

    /** The lower-cased common passwords (read-only). */
    public Set<String> commonPasswords() {
        return common;
    }

    private static Set<String> load() {
        Set<String> set = new HashSet<>();
        try (InputStream in = PasswordPolicy.class.getClassLoader().getResourceAsStream(COMMON_PASSWORDS_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + COMMON_PASSWORDS_RESOURCE);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String entry = line.trim();
                if (!entry.isEmpty() && !entry.startsWith("#")) {
                    set.add(entry.toLowerCase(Locale.ROOT));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return set;
    }
}
