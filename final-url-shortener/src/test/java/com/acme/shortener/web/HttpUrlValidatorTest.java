package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** REQ-1: target URLs must be absolute http/https URLs of at most 2048 characters. */
class HttpUrlValidatorTest {

    private final HttpUrlValidator validator = new HttpUrlValidator();

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/a", "http://example.com", "HTTPS://Example.com/x?y=z#f",
            "https://sub.example.co.uk:8443/path/to?q=1", "http://127.0.0.1/"})
    void acceptsAbsoluteHttpAndHttpsUrls(String url) {
        assertThat(validator.isValid(url, null)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://x", "not a url", "", "example.com", "/relative/path", "mailto:a@b.c",
            "javascript:alert(1)", "http:example.com", "http://", "https:///path", "file:///etc/passwd",
            "data:text/html,hi"})
    void rejectsNonHttpOrMalformedUrls(String url) {
        assertThat(validator.isValid(url, null)).isFalse();
    }

    @Test
    void acceptsExactly2048Characters() {
        String prefix = "https://example.com/";
        String url = prefix + "a".repeat(HttpUrlValidator.MAX_LENGTH - prefix.length());
        assertThat(url).hasSize(2048);
        assertThat(validator.isValid(url, null)).isTrue();
    }

    @Test
    void rejectsLongerThan2048Characters() {
        String prefix = "https://example.com/";
        String url = prefix + "a".repeat(HttpUrlValidator.MAX_LENGTH - prefix.length() + 1);
        assertThat(url).hasSize(2049);
        assertThat(validator.isValid(url, null)).isFalse();
    }

    @Test
    void nullIsLeftToNotBlank() {
        assertThat(validator.isValid(null, null)).isTrue();
    }
}
