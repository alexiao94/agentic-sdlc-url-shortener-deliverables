package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** REQ-3, REQ-4: the escape helper's behaviour, captured from the pre-refactor build. */
class HtmlEscapeTest {

    @Test
    void escapesAmpersandAngleBracketsAndQuotes() {
        assertThat(HtmlEscaper.e("&")).isEqualTo("&amp;");
        assertThat(HtmlEscaper.e("<")).isEqualTo("&lt;");
        assertThat(HtmlEscaper.e(">")).isEqualTo("&gt;");
        assertThat(HtmlEscaper.e("\"")).isEqualTo("&quot;");
        assertThat(HtmlEscaper.e("'")).isEqualTo("&#39;");
    }

    @Test
    void escapesAMixedValue() {
        assertThat(HtmlEscaper.e("<a href=\"x\">T&C's</a>"))
                .isEqualTo("&lt;a href=&quot;x&quot;&gt;T&amp;C&#39;s&lt;/a&gt;");
    }

    @Test
    void nullBecomesAnEmptyString() {
        assertThat(HtmlEscaper.e(null)).isEmpty();
    }

    @Test
    void plainAndNonAsciiTextIsUnchanged() {
        assertThat(HtmlEscaper.e("plain text 123")).isEqualTo("plain text 123");
        assertThat(HtmlEscaper.e("caf\u00e9 \u4e2d")).isEqualTo("caf\u00e9 \u4e2d");
        assertThat(HtmlEscaper.e("")).isEmpty();
    }
}
