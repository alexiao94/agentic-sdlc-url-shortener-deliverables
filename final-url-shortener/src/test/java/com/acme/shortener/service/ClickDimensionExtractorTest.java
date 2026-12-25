package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ClickDimensions;
import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClickDimensionExtractorTest {

    private static final String IP = "8.8.8.8";
    private static final String IPV6 = "2001:4860:4860::8888";
    private static final String UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 "
            + "(KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1";
    private static final Instant MORNING = Instant.parse("2025-03-10T00:00:01Z");
    private static final Instant EVENING = Instant.parse("2025-03-10T23:59:59Z");
    private static final Instant NEXT_DAY = Instant.parse("2025-03-11T00:00:00Z");

    private final ClickDimensionExtractor extractor;

    ClickDimensionExtractorTest() throws Exception {
        extractor = new ClickDimensionExtractor(
                new UserAgentClassifier(),
                new ReferrerHostExtractor(),
                new CountryResolver(CountryResolverTest.testCsv()),
                "unit-test-analytics-secret");
    }

    @Test
    void combinesAllDimensions() {
        ClickDimensions d = extractor.extract(IP, UA, "https://news.site.com/a?b=c", MORNING);

        assertThat(d.referrerDomain()).isEqualTo("news.site.com");
        assertThat(d.deviceClass()).isEqualTo("mobile");
        assertThat(d.browserClass()).isEqualTo("safari");
        assertThat(d.country()).isEqualTo("US");
        assertThat(d.visitorHash()).matches("^[0-9a-f]{64}$");
    }

    @Test
    void missingValuesBecomeUnknownOrOther() {
        ClickDimensions d = extractor.extract(null, null, null, MORNING);

        assertThat(d.referrerDomain()).isEqualTo("unknown");
        assertThat(d.deviceClass()).isEqualTo("other");
        assertThat(d.browserClass()).isEqualTo("other");
        assertThat(d.country()).isEqualTo("unknown");
        assertThat(d.visitorHash()).matches("^[0-9a-f]{64}$");
    }

    @Test
    void dimensionsFitTheStorageConstraints() {
        for (String ua : List.of(UA, "curl/8.5.0", "", "Mozilla/5.0 (Windows NT 10.0) Firefox/125.0")) {
            ClickDimensions d = extractor.extract("203.0.113.9", ua, "garbage", MORNING);
            assertThat(d.deviceClass()).isIn("desktop", "mobile", "tablet", "bot", "other");
            assertThat(d.browserClass()).isIn("chrome", "firefox", "safari", "edge", "other");
            assertThat(d.country()).matches("^([A-Z]{2}|unknown)$");
            assertThat(d.referrerDomain().length()).isLessThanOrEqualTo(253);
        }
    }

    @Test
    void visitorHashIsStableWithinAUtcDay() {
        String morning = extractor.extract(IP, UA, null, MORNING).visitorHash();
        String evening = extractor.extract(IP, UA, "https://other.example/", EVENING).visitorHash();

        assertThat(evening).isEqualTo(morning);
    }

    @Test
    void visitorHashChangesAcrossUtcDays() {
        String today = extractor.extract(IP, UA, null, EVENING).visitorHash();
        String tomorrow = extractor.extract(IP, UA, null, NEXT_DAY).visitorHash();

        assertThat(tomorrow).isNotEqualTo(today);
    }

    @Test
    void visitorHashDistinguishesVisitorsAndSecrets() {
        String a = extractor.extract(IP, UA, null, MORNING).visitorHash();
        String otherIp = extractor.extract("8.8.8.9", UA, null, MORNING).visitorHash();
        String otherUa = extractor.extract(IP, UA + " x", null, MORNING).visitorHash();
        ClickDimensionExtractor otherSecret = new ClickDimensionExtractor(
                new UserAgentClassifier(), new ReferrerHostExtractor(), new CountryResolver((java.nio.file.Path) null),
                "another-secret");

        assertThat(List.of(otherIp, otherUa, otherSecret.extract(IP, UA, null, MORNING).visitorHash()))
                .doesNotContain(a)
                .doesNotHaveDuplicates();
    }

    @Test
    void visitorHashNeverContainsTheIp() {
        for (String ip : List.of(IP, IPV6, "1.0.0.1", "127.0.0.1")) {
            String hash = extractor.extract(ip, UA, null, MORNING).visitorHash();
            assertThat(hash)
                    .doesNotContain(ip)
                    .doesNotContain(ip.replace(".", ""))
                    .doesNotContain(ip.replace(":", ""));
        }
    }

    @Test
    void outputContainsNoRawIpOrUserAgent() throws Exception {
        String referrer = "https://news.site.com/a?b=c";
        for (String ip : List.of(IP, IPV6)) {
            ClickDimensions d = extractor.extract(ip, UA, referrer, MORNING);

            String rendered = d.toString();
            assertThat(rendered).doesNotContain(ip).doesNotContain(UA).doesNotContain("/a?b=c");
            for (RecordComponent component : ClickDimensions.class.getRecordComponents()) {
                String value = String.valueOf(component.getAccessor().invoke(d));
                assertThat(value)
                        .doesNotContain(ip)
                        .doesNotContain(UA)
                        .doesNotContain("Mozilla")
                        .doesNotContain("iPhone")
                        .doesNotContain("?b=c");
            }
        }
        assertThat(ClickDimensions.class.getRecordComponents())
                .extracting(RecordComponent::getName)
                .containsExactly("referrerDomain", "deviceClass", "browserClass", "country", "visitorHash");
    }

    @Test
    void springConstructorUsesConfiguredSecretAndNoCsvMeansUnknownCountry() {
        ShortenerProperties properties = new ShortenerProperties(
                "http://localhost",
                "unit-test-analytics-secret",
                "pepper",
                null,
                new ShortenerProperties.RateLimit(60, 600, 300),
                new ShortenerProperties.Analytics(100_000, 1_000_000, 500),
                Duration.ofMinutes(10),
                List.of("api"),
                new ShortenerProperties.Geoip(null));
        ClickDimensionExtractor fromProperties = new ClickDimensionExtractor(
                new UserAgentClassifier(), new ReferrerHostExtractor(), new CountryResolver(properties), properties);

        ClickDimensions d = fromProperties.extract(IP, UA, null, MORNING);

        assertThat(d.country()).isEqualTo("unknown");
        assertThat(d.visitorHash()).isEqualTo(extractor.extract(IP, UA, null, MORNING).visitorHash());
    }
}
