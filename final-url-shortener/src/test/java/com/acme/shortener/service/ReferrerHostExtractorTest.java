package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ReferrerHostExtractorTest {

    private final ReferrerHostExtractor extractor = new ReferrerHostExtractor();

    @Test
    void reducesReferrerToHostOnly() {
        assertThat(extractor.host("https://news.site.com/a?b=c")).isEqualTo("news.site.com");
    }

    @ParameterizedTest
    @CsvSource({
            "HTTPS://News.Site.COM/Path, news.site.com",
            "http://user:pass@example.org:8080/x#frag, example.org",
            "https://example.com., example.com",
            "http://192.0.2.1/page, 192.0.2.1",
            "https://sub.domain.example.co.uk/very/long/path?with=query&and=more, sub.domain.example.co.uk"
    })
    void lowercasesAndStripsEverythingButTheHost(String referrer, String host) {
        assertThat(extractor.host(referrer)).isEqualTo(host);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "not a url",
            "garbage",
            "/relative/path",
            "news.site.com/a",
            "javascript:alert(1)",
            "ftp://files.example.com/x",
            "http://",
            "https://exa mple.com/",
            "http://under_score.example.com/",
            "%%%://???"
    })
    void missingOrGarbageReferrerIsUnknown(String referrer) {
        assertThat(extractor.host(referrer)).isEqualTo("unknown");
    }

    @Test
    void oversizedReferrerIsUnknown() {
        assertThat(extractor.host("https://example.com/" + "a".repeat(10_000))).isEqualTo("unknown");
        assertThat(extractor.host("https://" + "a".repeat(300) + ".com/")).isEqualTo("unknown");
    }
}
