package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.domain.Role;
import com.acme.shortener.error.EmailAlreadyRegisteredException;
import com.acme.shortener.error.KeyNotFoundException;
import com.acme.shortener.repository.ApiKeyRepository;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * API key lifecycle. Keys are stored only as hex HMAC-SHA-256(apiKeyPepper, key) and are never logged.
 */
@Service
public class ApiKeyService {

    static final String HMAC_ALGORITHM = "HmacSHA256";
    static final String BOOTSTRAP_OWNER = "bootstrap";
    static final String EMAIL_CONSTRAINT = "uq_api_keys_email_hash";
    static final String KEY_HASH_CONSTRAINT = "uq_api_keys_key_hash";
    private static final int KEY_BYTES = 32;
    private static final int MAX_CREATE_ATTEMPTS = 3;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder KEY_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    private final ApiKeyRepository repository;
    private final SecretKeySpec pepper;
    private final SecretKeySpec emailPepper;
    private final String bootstrapApiKey;

    public ApiKeyService(ApiKeyRepository repository, ShortenerProperties properties) {
        this.repository = repository;
        this.pepper = new SecretKeySpec(properties.apiKeyPepper().getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM);
        this.emailPepper = new SecretKeySpec(
                ("email|" + properties.apiKeyPepper()).getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM);
        this.bootstrapApiKey = properties.bootstrapApiKey();
    }

    /** Hex HMAC-SHA-256 of the key with the server-side pepper (64 lowercase hex characters). */
    public String hash(String apiKey) {
        return hmac(pepper, apiKey);
    }

    /** Hex HMAC-SHA-256 of the trimmed, lower-cased email with the key 'email|' + pepper. */
    public String hashEmail(String email) {
        return hmac(emailPepper, email.trim().toLowerCase(Locale.ROOT));
    }

    private static String hmac(SecretKeySpec key, String value) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA-256 is not available", ex);
        }
    }

    /** 32 bytes from SecureRandom, base64url without padding (43 characters). */
    public String generateKey() {
        byte[] bytes = new byte[KEY_BYTES];
        RANDOM.nextBytes(bytes);
        return KEY_ENCODER.encodeToString(bytes);
    }

    /** Creates a key; the plaintext is returned to the caller once and never stored. */
    public CreatedApiKey create(String owner, Role role) {
        for (int attempt = 1; ; attempt++) {
            String plaintext = generateKey();
            try {
                ApiKey key = repository.insert(hash(plaintext), owner, role);
                log.info("Created API key id={} role={}", key.id(), key.role());
                return new CreatedApiKey(key, plaintext);
            } catch (DuplicateKeyException ex) {
                if (attempt >= MAX_CREATE_ATTEMPTS) {
                    throw ex;
                }
            }
        }
    }

    /**
     * Self-service registration: a CLIENT key owned by the display name, with the email stored only as an
     * HMAC. Duplicate emails are detected by the unique constraint, never by a prior SELECT.
     */
    public CreatedApiKey register(String email, String displayName) {
        String emailHash = hashEmail(email);
        String owner = displayName.trim();
        for (int attempt = 1; ; attempt++) {
            String plaintext = generateKey();
            try {
                ApiKey key = repository.insert(hash(plaintext), owner, Role.CLIENT, emailHash);
                log.info("Registered API key id={} role={}", key.id(), key.role());
                return new CreatedApiKey(key, plaintext);
            } catch (DuplicateKeyException ex) {
                if (violates(ex, EMAIL_CONSTRAINT)) {
                    throw new EmailAlreadyRegisteredException();
                }
                if (attempt >= MAX_CREATE_ATTEMPTS || !violates(ex, KEY_HASH_CONSTRAINT)) {
                    throw ex;
                }
            }
        }
    }

    private static boolean violates(DuplicateKeyException ex, String constraint) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains(constraint)) {
                return true;
            }
        }
        return false;
    }

    /** Revokes a key; the next request using it is rejected. */
    public void revoke(long id) {
        if (!repository.revoke(id)) {
            throw new KeyNotFoundException();
        }
        log.info("Revoked API key id={}", id);
    }

    /** Looks up a non-revoked key by its hash. */
    public Optional<ApiKey> authenticate(String apiKey) {
        if (apiKey == null || apiKey.isEmpty()) {
            return Optional.empty();
        }
        return repository.findActiveByHash(hash(apiKey));
    }

    /** The key with this id when it exists and is not revoked; empty for unknown or revoked ids. */
    public Optional<ApiKey> findActive(long id) {
        return repository.findActiveById(id);
    }

    /** Seeds the configured bootstrap key as an OPERATOR key, only when no keys exist yet. */
    @EventListener(ApplicationReadyEvent.class)
    public void seedBootstrapKey() {
        if (bootstrapApiKey == null || bootstrapApiKey.isBlank()) {
            return;
        }
        if (repository.count() > 0) {
            return;
        }
        try {
            ApiKey key = repository.insert(hash(bootstrapApiKey), BOOTSTRAP_OWNER, Role.OPERATOR);
            log.info("Seeded bootstrap operator API key id={}", key.id());
        } catch (DuplicateKeyException ex) {
            // Another instance seeded the same key concurrently.
            log.info("Bootstrap operator API key already present");
        }
    }

    /** A newly created key together with its one-time plaintext. toString never reveals the plaintext. */
    public record CreatedApiKey(ApiKey key, String plaintext) {

        @Override
        public String toString() {
            return "CreatedApiKey[key=" + key + ", plaintext=***]";
        }
    }
}
