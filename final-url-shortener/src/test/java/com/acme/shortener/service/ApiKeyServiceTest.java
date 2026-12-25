package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.domain.Role;
import com.acme.shortener.error.EmailAlreadyRegisteredException;
import com.acme.shortener.error.KeyNotFoundException;
import com.acme.shortener.repository.ApiKeyRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

/** Pure logic of API key hashing, generation, creation, revocation and bootstrap seeding (REQ-9, NFR-6). */
class ApiKeyServiceTest {

    private final ApiKeyRepository repository = mock(ApiKeyRepository.class);

    private static ShortenerProperties properties(String pepper, String bootstrapKey) {
        return new ShortenerProperties("http://s.test", "secret", pepper, bootstrapKey,
                new ShortenerProperties.RateLimit(60, 600, 300),
                new ShortenerProperties.Analytics(100_000, 1_000_000, 500),
                Duration.ofMinutes(10), List.of("api"), new ShortenerProperties.Geoip(null));
    }

    private ApiKeyService service(String pepper, String bootstrapKey) {
        return new ApiKeyService(repository, properties(pepper, bootstrapKey));
    }

    @Test
    void hashIsHexHmacSha256WithPepper() {
        // RFC-style reference vector: HMAC-SHA-256(key="key", "The quick brown fox jumps over the lazy dog").
        String hash = service("key", null).hash("The quick brown fox jumps over the lazy dog");
        assertThat(hash).isEqualTo("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8");
    }

    @Test
    void hashIsDeterministicAndDependsOnPepper() {
        ApiKeyService a = service("pepper-a", null);
        ApiKeyService b = service("pepper-b", null);
        assertThat(a.hash("some-key")).isEqualTo(a.hash("some-key"))
                .hasSize(64).matches("^[0-9a-f]{64}$")
                .isNotEqualTo(b.hash("some-key"))
                .isNotEqualTo(a.hash("other-key"))
                .doesNotContain("some-key");
    }

    @Test
    void generatedKeysAre32RandomBytesBase64Url() {
        ApiKeyService service = service("pepper", null);
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String key = service.generateKey();
            assertThat(key).hasSize(43).matches("^[A-Za-z0-9_-]{43}$");
            assertThat(Base64.getUrlDecoder().decode(key)).hasSize(32);
            keys.add(key);
        }
        assertThat(keys).hasSize(1000);
    }

    @Test
    void createStoresOnlyTheHashAndReturnsPlaintextOnce() {
        ApiKeyService service = service("pepper", null);
        when(repository.insert(anyString(), eq("acme"), eq(Role.CLIENT)))
                .thenReturn(new ApiKey(7, "acme", Role.CLIENT, Instant.now(), null));

        ApiKeyService.CreatedApiKey created = service.create("acme", Role.CLIENT);

        verify(repository).insert(eq(service.hash(created.plaintext())), eq("acme"), eq(Role.CLIENT));
        assertThat(created.key().id()).isEqualTo(7);
        assertThat(created.toString()).doesNotContain(created.plaintext());
    }

    @Test
    void createRetriesOnHashCollision() {
        ApiKeyService service = service("pepper", null);
        when(repository.insert(anyString(), any(), any()))
                .thenThrow(new DuplicateKeyException("dup"))
                .thenReturn(new ApiKey(8, "acme", Role.OPERATOR, Instant.now(), null));

        assertThat(service.create("acme", Role.OPERATOR).key().id()).isEqualTo(8);
    }

    @Test
    void emailHashIsHmacOfTrimmedLowerCasedEmailWithDerivedKey() {
        // HMAC-SHA-256(key="email|key", "a@b.c") computed through the same primitive with the derived key.
        ApiKeyService service = service("key", null);
        String expected = service("email|key", null).hash("user@example.com");

        assertThat(service.hashEmail("  User@Example.COM ")).isEqualTo(expected)
                .matches("^[0-9a-f]{64}$")
                .isEqualTo(service.hashEmail("user@example.com"))
                .isNotEqualTo(service.hashEmail("other@example.com"));
    }

    @Test
    void registerCreatesClientKeyOwnedByDisplayNameWithEmailHash() {
        ApiKeyService service = service("pepper", null);
        when(repository.insert(anyString(), anyString(), any(), anyString()))
                .thenReturn(new ApiKey(11, "Ada Lovelace", Role.CLIENT, Instant.now(), null));

        ApiKeyService.CreatedApiKey created = service.register("  Ada@Example.com ", "  Ada Lovelace ");

        verify(repository).insert(eq(service.hash(created.plaintext())), eq("Ada Lovelace"), eq(Role.CLIENT),
                eq(service.hashEmail("ada@example.com")));
        assertThat(created.key().id()).isEqualTo(11);
        assertThat(created.toString()).doesNotContain(created.plaintext());
    }

    @Test
    void registerMapsEmailConstraintViolationToConflict() {
        ApiKeyService service = service("pepper", null);
        when(repository.insert(anyString(), anyString(), any(), anyString())).thenThrow(new DuplicateKeyException(
                "ERROR: duplicate key value violates unique constraint \"uq_api_keys_email_hash\""));

        assertThatThrownBy(() -> service.register("a@b.co", "Ada"))
                .isInstanceOf(EmailAlreadyRegisteredException.class)
                .hasMessage("This email is already registered");
        verify(repository, times(1)).insert(anyString(), anyString(), any(), anyString());
    }

    @Test
    void registerRetriesOnKeyHashCollision() {
        ApiKeyService service = service("pepper", null);
        when(repository.insert(anyString(), anyString(), any(), anyString()))
                .thenThrow(new DuplicateKeyException(
                        "ERROR: duplicate key value violates unique constraint \"uq_api_keys_key_hash\""))
                .thenReturn(new ApiKey(12, "Ada", Role.CLIENT, Instant.now(), null));

        assertThat(service.register("a@b.co", "Ada").key().id()).isEqualTo(12);
        verify(repository, times(2)).insert(anyString(), anyString(), any(), anyString());
    }

    @Test
    void revokeUnknownKeyThrowsKeyNotFound() {
        when(repository.revoke(99)).thenReturn(false);
        assertThatThrownBy(() -> service("pepper", null).revoke(99)).isInstanceOf(KeyNotFoundException.class);
    }

    @Test
    void authenticateLooksUpByHash() {
        ApiKeyService service = service("pepper", null);
        ApiKey key = new ApiKey(3, "acme", Role.CLIENT, Instant.now(), null);
        when(repository.findActiveByHash(service.hash("k1"))).thenReturn(Optional.of(key));

        assertThat(service.authenticate("k1")).contains(key);
        assertThat(service.authenticate("k2")).isEmpty();
        assertThat(service.authenticate("")).isEmpty();
    }

    @Test
    void findActiveReturnsActiveKeyById() {
        ApiKey key = new ApiKey(5, "acme", Role.CLIENT, Instant.now(), null);
        when(repository.findActiveById(5)).thenReturn(Optional.of(key));

        assertThat(service("pepper", null).findActive(5)).contains(key);
        verify(repository).findActiveById(5);
    }

    @Test
    void findActiveReturnsEmptyForRevokedOrUnknownIds() {
        // The repository filters revoked_at IS NULL, so a revoked key and an unknown id both come back empty.
        when(repository.findActiveById(6)).thenReturn(Optional.empty());
        when(repository.findActiveById(404)).thenReturn(Optional.empty());

        ApiKeyService service = service("pepper", null);
        assertThat(service.findActive(6)).isEmpty();
        assertThat(service.findActive(404)).isEmpty();
    }

    @Test
    void bootstrapSeedsOperatorKeyWhenTableIsEmpty() {
        ApiKeyService service = service("pepper", "bootstrap-secret-key");
        when(repository.count()).thenReturn(0L);
        when(repository.insert(anyString(), any(), any()))
                .thenReturn(new ApiKey(1, "bootstrap", Role.OPERATOR, Instant.now(), null));

        service.seedBootstrapKey();

        verify(repository).insert(service.hash("bootstrap-secret-key"), "bootstrap", Role.OPERATOR);
    }

    @Test
    void bootstrapDoesNothingWhenKeysExist() {
        ApiKeyService service = service("pepper", "bootstrap-secret-key");
        when(repository.count()).thenReturn(1L);

        service.seedBootstrapKey();

        verify(repository, never()).insert(anyString(), any(), any());
    }

    @Test
    void bootstrapDoesNothingWithoutConfiguredKey() {
        service("pepper", null).seedBootstrapKey();
        service("pepper", " ").seedBootstrapKey();

        verify(repository, never()).count();
        verify(repository, never()).insert(anyString(), any(), any());
    }

    @Test
    void bootstrapToleratesConcurrentSeedingByAnotherInstance() {
        ApiKeyService service = service("pepper", "bootstrap-secret-key");
        when(repository.count()).thenReturn(0L);
        when(repository.insert(anyString(), any(), any())).thenThrow(new DuplicateKeyException("dup"));

        service.seedBootstrapKey();

        verify(repository).insert(service.hash("bootstrap-secret-key"), "bootstrap", Role.OPERATOR);
    }
}
