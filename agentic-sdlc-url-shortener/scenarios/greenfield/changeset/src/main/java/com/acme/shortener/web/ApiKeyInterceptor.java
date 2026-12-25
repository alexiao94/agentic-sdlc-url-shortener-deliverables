package com.acme.shortener.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;

import com.acme.shortener.error.ShortenerException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Requires {@code X-API-Key} on the management API when keys are configured.
 * With no keys configured (local development) the API is open. Comparison is
 * constant-time to avoid leaking key prefixes through timing.
 */
public class ApiKeyInterceptor implements HandlerInterceptor {

    public static final String HEADER = "X-API-Key";
    private final List<byte[]> keys;

    public ApiKeyInterceptor(Set<String> keys) {
        this.keys = keys.stream().filter(k -> !k.isBlank()).map(k -> k.getBytes(StandardCharsets.UTF_8)).toList();
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (keys.isEmpty()) {
            return true;
        }
        String presented = request.getHeader(HEADER);
        if (presented == null) {
            throw new ShortenerException.Unauthorized();
        }
        byte[] candidate = presented.getBytes(StandardCharsets.UTF_8);
        boolean ok = false;
        for (byte[] key : keys) {
            ok |= MessageDigest.isEqual(candidate, key);
        }
        if (!ok) {
            throw new ShortenerException.Unauthorized();
        }
        return true;
    }
}
