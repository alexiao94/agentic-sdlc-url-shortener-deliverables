package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class CountryResolverTest {

    static Path testCsv() throws URISyntaxException {
        return Path.of(CountryResolverTest.class.getResource("/geoip/test-country.csv").toURI());
    }

    private final CountryResolver resolver;

    CountryResolverTest() throws URISyntaxException {
        resolver = new CountryResolver(testCsv());
    }

    @ParameterizedTest
    @CsvSource({
            "1.0.0.0, AU",
            "1.0.0.128, AU",
            "1.0.0.255, AU",
            "8.8.8.8, US",
            "81.2.69.160, GB",
            "193.0.4.1, NL"
    })
    void ipv4Hits(String ip, String country) {
        assertThat(resolver.resolve(ip)).isEqualTo(country);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0.1.0", "0.255.255.255", "8.8.9.0", "127.0.0.1", "255.255.255.255", "10.0.0.0"})
    void ipv4Misses(String ip) {
        assertThat(resolver.resolve(ip)).isEqualTo("unknown");
    }

    @ParameterizedTest
    @CsvSource({
            "2001:4860:4860::8888, US",
            "2001:4860::, US",
            "[2a00:1450:4001:82a::200e], IE",
            "2A00:1450:FFFF:FFFF:FFFF:FFFF:FFFF:FFFF, IE",
            "::ffff:8.8.8.8, US"
    })
    void ipv6Hits(String ip, String country) {
        assertThat(resolver.resolve(ip)).isEqualTo(country);
    }

    @ParameterizedTest
    @ValueSource(strings = {"::1", "2001:4861::1", "2a00:1451::", "fe80::1", "2001:db8::1"})
    void ipv6Misses(String ip) {
        assertThat(resolver.resolve(ip)).isEqualTo("unknown");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not-an-ip", "example.com", "999.1.1.1", "1.2.3", "abc", "1.2.3.4.5", "::g"})
    void invalidAddressesAreUnknownWithoutDnsLookup(String ip) {
        assertThat(resolver.resolve(ip)).isEqualTo("unknown");
    }

    @Test
    void withoutCsvEverythingIsUnknown() {
        CountryResolver empty = new CountryResolver((Path) null);
        assertThat(empty.resolve("8.8.8.8")).isEqualTo("unknown");
        assertThat(empty.resolve("2001:4860:4860::8888")).isEqualTo("unknown");
    }

    @Test
    void missingConfiguredCsvFailsFast() {
        assertThatThrownBy(() -> new CountryResolver(Path.of("does/not/exist.csv")))
                .isInstanceOf(UncheckedIOException.class);
    }
}
