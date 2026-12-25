package com.acme.shortener.web;

import java.nio.charset.StandardCharsets;
import org.springframework.web.util.HtmlUtils;

/** HTML escaping: every interpolated value of every page goes through {@link #e(String)}. */
public final class HtmlEscaper {

    private HtmlEscaper() {
    }

    /** HTML-escapes a value; null renders as an empty string. */
    public static String e(String value) {
        return value == null ? "" : HtmlUtils.htmlEscape(value, StandardCharsets.UTF_8.name());
    }
}
