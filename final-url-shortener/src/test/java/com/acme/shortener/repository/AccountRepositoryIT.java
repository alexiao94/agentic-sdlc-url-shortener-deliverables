package com.acme.shortener.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.domain.Role;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/** REQ-1, REQ-12, REQ-13: V6 schema, key-less web accounts and single-use set-password tokens. */
class AccountRepositoryIT extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    @Autowired
    ApiKeyRepository accounts;

    @Autowired
    SetPasswordTokenRepository tokens;

    @Autowired
    JdbcTemplate jdbc;

    private static String hex64() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 64);
    }

    private ApiKey newAccount() {
        return accounts.insertWebAccount("web-test", hex64(), "$2a$12$" + "x".repeat(53));
    }

    @Test
    void webAccountHasNoKeyHashAndCanBeFoundByEmailHash() {
        String emailHash = hex64();
        ApiKey account = accounts.insertWebAccount("web-abc", emailHash, "$2a$12$" + "y".repeat(53));

        assertThat(account.role()).isEqualTo(Role.CLIENT);
        assertThat(account.sessionEpoch()).isZero();
        assertThat(jdbc.queryForObject("SELECT key_hash FROM api_keys WHERE id = ?", String.class, account.id()))
                .isNull();
        Optional<ApiKeyRepository.Credentials> credentials = accounts.findCredentialsByEmailHash(emailHash);
        assertThat(credentials).isPresent();
        assertThat(credentials.get().id()).isEqualTo(account.id());
        assertThat(credentials.get().passwordHash()).startsWith("$2a$12$");
        assertThat(accounts.findCredentialsByEmailHash(hex64())).isEmpty();
    }

    @Test
    void manyNullKeyHashRowsAreAllowedButDuplicateEmailIsNot() {
        String emailHash = hex64();
        accounts.insertWebAccount("w1", emailHash, "$2a$12$" + "a".repeat(53));
        accounts.insertWebAccount("w2", hex64(), "$2a$12$" + "b".repeat(53));
        assertThatThrownBy(() -> accounts.insertWebAccount("w3", emailHash, "$2a$12$" + "c".repeat(53)))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void rowWithoutAnyCredentialViolatesTheCheckConstraint() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO api_keys (key_hash, owner, role) VALUES (NULL, 'nobody', 'CLIENT')"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_api_keys_credential");
    }

    @Test
    void legacyAccountWithoutPasswordHasNullCredentialHash() {
        String emailHash = hex64();
        accounts.insert(hex64(), "legacy", Role.CLIENT, emailHash);
        assertThat(accounts.findCredentialsByEmailHash(emailHash)).get()
                .extracting(ApiKeyRepository.Credentials::passwordHash).isNull();
    }

    @Test
    void revokedAccountsAreNotFoundByEmailHash() {
        String emailHash = hex64();
        ApiKey account = accounts.insertWebAccount("w", emailHash, "$2a$12$" + "d".repeat(53));
        accounts.revoke(account.id());
        assertThat(accounts.findCredentialsByEmailHash(emailHash)).isEmpty();
    }

    @Test
    void updatePasswordAndBumpSessionEpoch() {
        String emailHash = hex64();
        ApiKey account = accounts.insertWebAccount("w", emailHash, "$2a$12$" + "e".repeat(53));

        assertThat(accounts.updatePassword(account.id(), "$2a$12$" + "f".repeat(53))).isTrue();
        assertThat(accounts.updatePassword(-1, "$2a$12$" + "f".repeat(53))).isFalse();
        assertThat(accounts.findCredentialsByEmailHash(emailHash)).get()
                .extracting(ApiKeyRepository.Credentials::passwordHash).isEqualTo("$2a$12$" + "f".repeat(53));

        assertThat(accounts.bumpSessionEpoch(account.id())).contains(1L);
        assertThat(accounts.bumpSessionEpoch(account.id())).contains(2L);
        assertThat(accounts.findActiveById(account.id())).get().extracting(ApiKey::sessionEpoch).isEqualTo(2L);
        assertThat(accounts.bumpSessionEpoch(-1)).isEmpty();
    }

    @Test
    void emailHashIsSetOnlyWhenAbsentAndStaysUnique() {
        ApiKey legacy = accounts.insert(hex64(), "legacy-owner", Role.CLIENT);
        assertThat(accounts.findEmailHash(legacy.id())).isEmpty();

        String emailHash = hex64();
        assertThat(accounts.setEmailHashIfAbsent(legacy.id(), emailHash)).isTrue();
        assertThat(accounts.findEmailHash(legacy.id())).contains(emailHash);
        assertThat(accounts.setEmailHashIfAbsent(legacy.id(), hex64())).isFalse();
        assertThat(accounts.findEmailHash(legacy.id())).contains(emailHash);

        ApiKey other = accounts.insert(hex64(), "other-owner", Role.CLIENT);
        assertThatThrownBy(() -> accounts.setEmailHashIfAbsent(other.id(), emailHash))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void onlyOneActiveTokenPerAccount() {
        ApiKey account = newAccount();
        tokens.insert(account.id(), hex64(), NOW.plusSeconds(3600));
        assertThatThrownBy(() -> tokens.insert(account.id(), hex64(), NOW.plusSeconds(3600)))
                .isInstanceOf(DuplicateKeyException.class);

        assertThat(tokens.invalidateActive(account.id(), NOW)).isEqualTo(1);
        tokens.insert(account.id(), hex64(), NOW.plusSeconds(3600));
        assertThat(tokens.invalidateActive(account.id(), NOW)).isEqualTo(1);
        assertThat(tokens.invalidateActive(account.id(), NOW)).isZero();
    }

    @Test
    void invalidatedTokenCannotBeConsumed() {
        ApiKey account = newAccount();
        String hash = hex64();
        tokens.insert(account.id(), hash, NOW.plusSeconds(3600));
        tokens.invalidateActive(account.id(), NOW);
        assertThat(tokens.consume(hash, NOW)).isEmpty();
    }

    @Test
    void consumeIsSingleUse() {
        ApiKey account = newAccount();
        String hash = hex64();
        tokens.insert(account.id(), hash, NOW.plusSeconds(3600));

        assertThat(tokens.consume(hash, NOW)).contains(account.id());
        assertThat(tokens.consume(hash, NOW)).isEmpty();
    }

    @Test
    void expiredAndUnknownTokensReturnEmpty() {
        ApiKey account = newAccount();
        String hash = hex64();
        tokens.insert(account.id(), hash, NOW.plusSeconds(3600));

        assertThat(tokens.consume(hash, NOW.plusSeconds(3600))).isEmpty();
        assertThat(tokens.consume(hash, NOW.plusSeconds(7200))).isEmpty();
        assertThat(tokens.consume(hex64(), NOW)).isEmpty();
        // An expired token that was never consumed is still usable by nobody, but consumption is unchanged.
        assertThat(tokens.consume(hash, NOW)).contains(account.id());
    }

    @Test
    void malformedTokenHashViolatesTheCheckConstraint() {
        ApiKey account = newAccount();
        assertThatThrownBy(() -> tokens.insert(account.id(), "A".repeat(64), NOW.plusSeconds(60)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
