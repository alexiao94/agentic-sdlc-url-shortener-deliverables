package com.acme.shortener.security;

import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.error.ErrorEnvelopeWriter;
import com.acme.shortener.service.ApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates management requests by API key, from {@code Authorization: Bearer <key>} and/or
 * {@code X-API-Key: <key>}. A malformed header, two differing keys, or an unknown or revoked key is
 * rejected with 401. The key is looked up in the database on every request, so revocation is effective
 * on the next request. The key is never logged.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    private static final String BEARER_SCHEME = "Bearer ";
    private static final int MAX_KEY_LENGTH = 256;

    private final ApiKeyService apiKeyService;
    private final ErrorEnvelopeWriter envelopeWriter;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    public ApiKeyAuthenticationFilter(ApiKeyService apiKeyService, ErrorEnvelopeWriter envelopeWriter) {
        this.apiKeyService = apiKeyService;
        this.envelopeWriter = envelopeWriter;
    }

    /** Only the protected surfaces read credentials; public paths (redirects, probes, docs) never do. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean protectedPath = path.equals("/api") || path.startsWith("/api/")
                || path.equals("/actuator/prometheus") || path.startsWith("/actuator/prometheus/");
        return !protectedPath;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        List<String> authorization = headerValues(request, HttpHeaders.AUTHORIZATION);
        List<String> apiKeyHeader = headerValues(request, API_KEY_HEADER);
        if (authorization.isEmpty() && apiKeyHeader.isEmpty()) {
            // No credentials: anonymous; the authorization rules answer 401 for protected paths.
            chain.doFilter(request, response);
            return;
        }
        if (authorization.size() > 1 || apiKeyHeader.size() > 1) {
            reject(response, "Malformed API key headers");
            return;
        }

        String bearerKey = null;
        if (!authorization.isEmpty()) {
            bearerKey = parseBearer(authorization.getFirst());
            if (bearerKey == null) {
                reject(response, "Malformed Authorization header");
                return;
            }
        }
        String headerKey = null;
        if (!apiKeyHeader.isEmpty()) {
            headerKey = apiKeyHeader.getFirst();
            if (!isWellFormed(headerKey)) {
                reject(response, "Malformed X-API-Key header");
                return;
            }
        }
        if (bearerKey != null && headerKey != null && !constantTimeEquals(bearerKey, headerKey)) {
            reject(response, "Authorization and X-API-Key headers carry different keys");
            return;
        }

        String key = bearerKey != null ? bearerKey : headerKey;
        Optional<ApiKey> found = apiKeyService.authenticate(key);
        if (found.isEmpty()) {
            reject(response, "A valid API key is required");
            return;
        }

        ApiKey apiKey = found.get();
        ApiKeyPrincipal principal = new ApiKeyPrincipal(apiKey.id(), apiKey.owner(), apiKey.role());
        UsernamePasswordAuthenticationToken authentication = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + apiKey.role().name())));
        SecurityContext securityContext = contextHolder.createEmptyContext();
        securityContext.setAuthentication(authentication);
        contextHolder.setContext(securityContext);
        chain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, String message) throws IOException {
        contextHolder.clearContext();
        envelopeWriter.write(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", message);
    }

    /** Returns the token of a well-formed {@code Bearer <token>} header, or null. */
    static String parseBearer(String header) {
        if (header.length() <= BEARER_SCHEME.length()
                || !header.regionMatches(true, 0, BEARER_SCHEME, 0, BEARER_SCHEME.length())) {
            return null;
        }
        String token = header.substring(BEARER_SCHEME.length());
        return isWellFormed(token) ? token : null;
    }

    /**
     * A key is 1 to 256 visible ASCII characters with no whitespace. Public so that the web sign-in
     * applies exactly the same rule as the API.
     */
    public static boolean isWellFormed(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> headerValues(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (values == null) {
            return List.of();
        }
        List<String> list = new java.util.ArrayList<>();
        while (values.hasMoreElements()) {
            list.add(values.nextElement());
        }
        return list;
    }
}
