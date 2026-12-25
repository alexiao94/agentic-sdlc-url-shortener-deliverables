package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.acme.shortener.service.UserAgentClassifier.Browser;
import com.acme.shortener.service.UserAgentClassifier.Device;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class UserAgentClassifierTest {

    private final UserAgentClassifier classifier = new UserAgentClassifier();

    static Stream<Arguments> userAgents() {
        return Stream.of(
                // desktop
                Arguments.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Chrome/124.0.0.0 Safari/537.36", Device.DESKTOP, Browser.CHROME),
                Arguments.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:125.0) Gecko/20100101 Firefox/125.0",
                        Device.DESKTOP, Browser.FIREFOX),
                Arguments.of("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) "
                        + "Version/17.4 Safari/605.1.15", Device.DESKTOP, Browser.SAFARI),
                Arguments.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Chrome/124.0.0.0 Safari/537.36 Edg/124.0.2478.51", Device.DESKTOP, Browser.EDGE),
                Arguments.of("Mozilla/5.0 (X11; Linux x86_64; rv:124.0) Gecko/20100101 Firefox/124.0",
                        Device.DESKTOP, Browser.FIREFOX),
                Arguments.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Chrome/124.0.0.0 Safari/537.36 OPR/109.0.0.0", Device.DESKTOP, Browser.OTHER),
                // mobile
                Arguments.of("Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 "
                        + "(KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1", Device.MOBILE, Browser.SAFARI),
                Arguments.of("Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Chrome/124.0.6367.82 Mobile Safari/537.36", Device.MOBILE, Browser.CHROME),
                Arguments.of("Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 "
                        + "(KHTML, like Gecko) CriOS/124.0.6367.88 Mobile/15E148 Safari/604.1", Device.MOBILE, Browser.CHROME),
                Arguments.of("Mozilla/5.0 (Android 14; Mobile; rv:125.0) Gecko/125.0 Firefox/125.0",
                        Device.MOBILE, Browser.FIREFOX),
                Arguments.of("Mozilla/5.0 (Linux; Android 10; HD1913) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Chrome/124.0.6367.82 Mobile Safari/537.36 EdgA/124.0.2478.64", Device.MOBILE, Browser.EDGE),
                // tablet
                Arguments.of("Mozilla/5.0 (iPad; CPU OS 17_4 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) "
                        + "Version/17.4 Mobile/15E148 Safari/604.1", Device.TABLET, Browser.SAFARI),
                Arguments.of("Mozilla/5.0 (Linux; Android 13; SM-X700) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Chrome/124.0.0.0 Safari/537.36", Device.TABLET, Browser.CHROME),
                Arguments.of("Mozilla/5.0 (Linux; Android 9; KFTRWI) AppleWebKit/537.36 (KHTML, like Gecko) "
                        + "Silk/124.2.1 like Chrome/124.0.6367.179 Safari/537.36", Device.TABLET, Browser.CHROME),
                // bot
                Arguments.of("Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)",
                        Device.BOT, Browser.OTHER),
                Arguments.of("Mozilla/5.0 (compatible; bingbot/2.0; +http://www.bing.com/bingbot.htm)",
                        Device.BOT, Browser.OTHER),
                Arguments.of("curl/8.5.0", Device.BOT, Browser.OTHER),
                Arguments.of("facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)",
                        Device.BOT, Browser.OTHER),
                Arguments.of("python-requests/2.31.0", Device.BOT, Browser.OTHER),
                // other
                Arguments.of("SomethingCompletelyDifferent/1.0", Device.OTHER, Browser.OTHER),
                Arguments.of("Mozilla/5.0 (PlayStation; PlayStation 5/2.26) AppleWebKit/605.1.15 (KHTML, like Gecko)",
                        Device.OTHER, Browser.OTHER));
    }

    @ParameterizedTest(name = "[{index}] {1}/{2}: {0}")
    @MethodSource("userAgents")
    void classifiesUserAgentsIntoBuckets(String userAgent, Device device, Browser browser) {
        assertThat(classifier.device(userAgent)).isEqualTo(device);
        assertThat(classifier.browser(userAgent)).isEqualTo(browser);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void missingUserAgentIsOther(String userAgent) {
        assertThat(classifier.device(userAgent)).isEqualTo(Device.OTHER);
        assertThat(classifier.browser(userAgent)).isEqualTo(Browser.OTHER);
    }

    @Test
    void labelsMatchStoredValues() {
        assertThat(Stream.of(Device.values()).map(Device::label))
                .containsExactly("desktop", "mobile", "tablet", "bot", "other");
        assertThat(Stream.of(Browser.values()).map(Browser::label))
                .containsExactly("chrome", "firefox", "safari", "edge", "other");
    }

    @Test
    void veryLongUserAgentIsHandled() {
        String ua = "Mozilla/5.0 (Windows NT 10.0) Firefox/125.0 " + "x".repeat(100_000);
        assertThat(classifier.device(ua)).isEqualTo(Device.DESKTOP);
        assertThat(classifier.browser(ua)).isEqualTo(Browser.FIREFOX);
    }
}
