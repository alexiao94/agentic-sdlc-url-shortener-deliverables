package com.acme.shortener.validation;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.acme.shortener.error.ShortenerException.InvalidAlias;
import com.acme.shortener.error.ShortenerException.InvalidUrl;

/**
 * Input validation. A shortener is an open redirector by design, so this is
 * the primary abuse control: http(s) only, no embedded credentials, no links
 * back to ourselves (redirect loops) and, by default, no private destinations.
 * No DNS lookups are made here: resolution at create time would be slow and
 * would not protect against DNS rebinding anyway.
 */
public final class UrlValidator {

    public static final Pattern ALIAS = Pattern.compile("^[A-Za-z0-9_-]{3,32}$");
    public static final Set<String> RESERVED_ALIASES =
            Set.of("api", "docs", "healthz", "readyz", "static", "admin", "error", "favicon.ico");
    private static final Set<String> SCHEMES = Set.of("http", "https");
    private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private UrlValidator() {
    }

    public static String validateUrl(String raw, int maxLength, String ownHost, boolean blockPrivate) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidUrl("URL must not be empty");
        }
        String url = raw.strip();
        if (url.length() > maxLength) {
            throw new InvalidUrl("URL exceeds " + maxLength + " characters");
        }
        if (url.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new InvalidUrl("URL must not contain whitespace or control characters");
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidUrl("URL is malformed");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!SCHEMES.contains(scheme)) {
            throw new InvalidUrl("Only http and https URLs are allowed");
        }
        if (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@")) {
            throw new InvalidUrl("URLs with embedded credentials are not allowed");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new InvalidUrl("URL must include a valid host");
        }
        host = host.toLowerCase(Locale.ROOT);
        if (uri.getPort() > 65535) {
            throw new InvalidUrl("URL port is out of range");
        }
        if (host.equals(ownHost)) {
            throw new InvalidUrl("URL must not point back to this shortener");
        }
        if (blockPrivate && isPrivateHost(host)) {
            throw new InvalidUrl("URL must not point to a private or loopback address");
        }
        return url;
    }

    public static String validateAlias(String alias) {
        if (alias == null || !ALIAS.matcher(alias).matches()) {
            throw new InvalidAlias("Alias must be 3-32 characters of letters, digits, '-' or '_'");
        }
        if (RESERVED_ALIASES.contains(alias.toLowerCase(Locale.ROOT))) {
            throw new InvalidAlias("Alias '" + alias + "' is reserved");
        }
        return alias;
    }

    static boolean isPrivateHost(String host) {
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".internal")
                || host.endsWith(".local")) {
            return true;
        }
        boolean ipv6 = host.startsWith("[") && host.endsWith("]");
        if (!ipv6 && !IPV4_LITERAL.matcher(host).matches()) {
            return false; // a hostname; deliberately not resolved (see class comment)
        }
        try {
            // Literal addresses only, so getByName performs no DNS lookup.
            InetAddress ip = InetAddress.getByName(ipv6 ? host.substring(1, host.length() - 1) : host);
            return ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress()
                    || ip.isAnyLocalAddress() || ip.isMulticastAddress() || isUniqueLocalV6(ip);
        } catch (Exception e) {
            return true; // unparseable literal: fail closed
        }
    }

    private static boolean isUniqueLocalV6(InetAddress ip) {
        byte[] b = ip.getAddress();
        return b.length == 16 && (b[0] & 0xFE) == 0xFC; // fc00::/7
    }
}
