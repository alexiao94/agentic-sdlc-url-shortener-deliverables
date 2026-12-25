package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.error.ErrorEnvelopeWriter;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.RedisRateLimiter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.web.csrf.CsrfTokenRepository;

/** REQ-1, REQ-2: literal client-address hashes captured from the pre-refactor code. */
class ClientAddressHashCharacterisationTest {

    static final String FIXED_INPUT = "analytics-secret";
    static final String PROFILE_INPUT = "test-analytics-secret-not-for-production";

    static ShortenerProperties properties(String value) {
        return new ShortenerProperties("http://localhost", value, "pepper", null,
                new ShortenerProperties.RateLimit(60, 600, 300),
                new ShortenerProperties.Analytics(100_000, 1_000_000, 500), Duration.ofMinutes(10),
                List.of("api", "healthz", "readyz"), new ShortenerProperties.Geoip(null));
    }

    static Map<String, String> expected() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ipv4", "a9ad4b66722c355c3b8280c814caa8fff5b7228d8277a2f907a13c136eeb27d2");
        m.put("ipv6", "3b64ce12d52ebf64dd7338c76c48e352b93245ec65359763cd8e27bf55a991fe");
        m.put("empty", "4b87887548b8e00d2203c89c2f72e9260661bd932dc473e6238257d5c137ad7a");
        m.put("null", "4b87887548b8e00d2203c89c2f72e9260661bd932dc473e6238257d5c137ad7a");
        m.put("testProfileIpv4", "d2beba3f1728b9509903a4685417fa8d950009a365999af0eb72e950c94cc9b7");
        return m;
    }

    private static Map<String, String> viaFilter() {
        RateLimitFilter filter = new RateLimitFilter(mock(RedisRateLimiter.class), properties(FIXED_INPUT),
                new ErrorEnvelopeWriter(), new SimpleMeterRegistry());
        RateLimitFilter profile = new RateLimitFilter(mock(RedisRateLimiter.class),
                properties(PROFILE_INPUT), new ErrorEnvelopeWriter(), new SimpleMeterRegistry());
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ipv4", filter.hashIp("198.51.100.23"));
        m.put("ipv6", filter.hashIp("2001:db8::8a2e:370:7334"));
        m.put("empty", filter.hashIp(""));
        m.put("null", filter.hashIp(null));
        m.put("testProfileIpv4", profile.hashIp(RateLimitKeyIT.IP));
        return m;
    }

    private static WebLoginController login(String value) {
        return new WebLoginController(mock(AccountService.class), mock(ApiKeyService.class),
                mock(WebSessionRepository.class), mock(RedisRateLimiter.class), mock(CsrfTokenRepository.class),
                properties(value));
    }

    private static Map<String, String> viaLoginController() {
        WebLoginController controller = login(FIXED_INPUT);
        WebLoginController profile = login(PROFILE_INPUT);
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ipv4", controller.hashIp("198.51.100.23"));
        m.put("ipv6", controller.hashIp("2001:db8::8a2e:370:7334"));
        m.put("empty", controller.hashIp(""));
        m.put("null", controller.hashIp(null));
        m.put("testProfileIpv4", profile.hashIp(RateLimitKeyIT.IP));
        return m;
    }

    @Test
    void rateLimitFilterHashesMatchTheCapturedLiterals() {
        assertThat(viaFilter()).isEqualTo(expected());
    }

    @Test
    void loginControllerHashesMatchTheCapturedLiterals() {
        assertThat(viaLoginController()).isEqualTo(expected());
    }
}
