package com.acme.shortener.service;

import com.acme.shortener.domain.ClickDimensions;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Reduces a Referer header to its lowercased host only; path, query, fragment, user info and port
 * are discarded. Missing or unparseable referrers become {@code unknown}.
 */
@Component
public class ReferrerHostExtractor {

    static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_REFERRER_LENGTH = 4096;
    private static final Pattern HOST = Pattern.compile("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$");

    public String host(String referrer) {
        if (referrer == null || referrer.isBlank() || referrer.length() > MAX_REFERRER_LENGTH) {
            return ClickDimensions.UNKNOWN;
        }
        try {
            URI uri = new URI(referrer.trim());
            String scheme = uri.getScheme();
            if (scheme == null) {
                return ClickDimensions.UNKNOWN;
            }
            String s = scheme.toLowerCase(Locale.ROOT);
            if (!s.equals("http") && !s.equals("https")) {
                return ClickDimensions.UNKNOWN;
            }
            String host = uri.getHost();
            if (host == null) {
                return ClickDimensions.UNKNOWN;
            }
            host = host.toLowerCase(Locale.ROOT);
            if (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
            if (host.isEmpty() || host.length() > MAX_HOST_LENGTH || !HOST.matcher(host).matches()) {
                return ClickDimensions.UNKNOWN;
            }
            return host;
        } catch (URISyntaxException | RuntimeException e) {
            return ClickDimensions.UNKNOWN;
        }
    }
}
