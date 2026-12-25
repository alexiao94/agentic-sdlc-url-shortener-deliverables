package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * HMAC-SHA256 of a client address, keyed with {@code "ratelimit|" + analytics secret}, as lower-case hex.
 * Rate-limit keys hold only this value, never the address. Thread-safe: the key is immutable and a
 * {@link Mac} is created per call. Nothing is logged.
 */
@Component
public class ClientAddressHasher {

    private static final String HMAC = "HmacSHA256";

    private final SecretKeySpec key;

    public ClientAddressHasher(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("shortener.analytics-secret must be set");
        }
        this.key = new SecretKeySpec(("ratelimit|" + secret).getBytes(StandardCharsets.UTF_8), HMAC);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ClientAddressHasher(ShortenerProperties properties) {
        this(properties.analyticsSecret());
    }

    /** Hex HMAC of the address; a null address is hashed as the empty string. */
    public String hash(String address) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(key);
            return HexFormat.of().formatHex(
                    mac.doFinal((address == null ? "" : address).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
