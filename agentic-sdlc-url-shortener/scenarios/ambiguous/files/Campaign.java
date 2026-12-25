package com.acme.shortener.domain;

import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Campaign attribution taken from the UTM parameters on the short link
 * ({@code /abc123?utm_source=newsletter&utm_campaign=spring}). Values are
 * untrusted input: they are normalised to a small safe alphabet and capped
 * at 100 characters before they are stored or shown.
 */
public record Campaign(String source, String medium, String campaign) {

    public static final Campaign NONE = new Campaign(null, null, null);
    static final int MAX_LENGTH = 100;
    private static final Pattern UNSAFE = Pattern.compile("[^a-z0-9._-]");

    public static Campaign fromQuery(UnaryOperator<String> param) {
        return new Campaign(clean(param.apply("utm_source")), clean(param.apply("utm_medium")),
                clean(param.apply("utm_campaign")));
    }

    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String v = UNSAFE.matcher(raw.strip().toLowerCase(Locale.ROOT).replace(' ', '-')).replaceAll("");
        if (v.isEmpty()) {
            return null;
        }
        return v.length() > MAX_LENGTH ? v.substring(0, MAX_LENGTH) : v;
    }
}
