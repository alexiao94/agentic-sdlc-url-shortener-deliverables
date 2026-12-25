package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.acme.shortener.MutableClock;
import com.acme.shortener.TestcontainersConfiguration;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.domain.Role;
import com.acme.shortener.error.EmailAlreadyRegisteredException;
import com.acme.shortener.error.KeyNotFoundException;
import com.acme.shortener.error.PasswordAlreadySetException;
import com.acme.shortener.service.AccountService.IssuedLink;
import com.acme.shortener.service.AccountService.PasswordPolicyViolationException;
import com.acme.shortener.service.AccountService.RedeemStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** AccountService against real PostgreSQL with a controllable clock (REQ-1, 3, 5, 8, 12, 13, 14). */
@SpringBootTest
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, AccountServiceIT.ClockTestConfiguration.class})
class AccountServiceIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockTestConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2032-05-01T10:00:00Z"));
        }
    }

    @Autowired
    AccountService service;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MutableClock clock;

    @BeforeEach
    void resetClock() {
        clock.set(Instant.parse("2032-05-01T10:00:00Z"));
    }

    private static String email() {
        return "acct-" + UUID.randomUUID() + "@example.com";
    }

    private static String password() {
        return "Pw-" + UUID.randomUUID();
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT * FROM api_keys WHERE id = ?", id);
    }

    private long legacyAccount() {
        return apiKeyService.create("legacy", Role.CLIENT).key().id();
    }

    @Test
    void registerCreatesKeylessAccountWithBcryptHashAndNonPersonalOwner() {
        String email = email();
        String password = password();

        ApiKey account = service.register(email, password);

        Map<String, Object> row = row(account.id());
        assertThat(row.get("key_hash")).isNull();
        assertThat(row.get("role")).isEqualTo("CLIENT");
        String hash = (String) row.get("password_hash");
        assertThat(hash).startsWith("$2").doesNotContain(password);
        String emailHash = apiKeyService.hashEmail(email);
        assertThat(row.get("owner")).isEqualTo("web-" + emailHash.substring(0, 12));
        assertThat((String) row.get("owner")).doesNotContain(email.substring(0, 8));
        assertThat(service.verify(email, password)).contains(account.id());
    }

    @Test
    void sameEmailAndPasswordGiveDifferentSaltedHashes() {
        String password = password();
        long a = service.register(email(), password).id();
        long b = service.register(email(), password).id();

        assertThat(row(a).get("password_hash")).isNotEqualTo(row(b).get("password_hash"));
    }

    @Test
    void duplicateEmailInOtherCaseIsRejectedAndAddsNoRow() {
        String local = "dup-" + UUID.randomUUID();
        service.register(local + "@example.com", password());
        long before = jdbc.queryForObject("SELECT count(*) FROM api_keys", Long.class);

        assertThatThrownBy(() -> service.register(" " + local.toUpperCase() + "@EXAMPLE.COM ", password()))
                .isInstanceOf(EmailAlreadyRegisteredException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys", Long.class)).isEqualTo(before);
    }

    @Test
    void registerRejectsPolicyViolationsWithoutCreatingAnAccount() {
        long before = jdbc.queryForObject("SELECT count(*) FROM api_keys", Long.class);

        assertThatThrownBy(() -> service.register(email(), "short"))
                .isInstanceOf(PasswordPolicyViolationException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys", Long.class)).isEqualTo(before);
    }

    @Test
    void verifyCoversWrongUnknownPasswordlessAndRevokedAccounts() {
        String email = email();
        String password = password();
        ApiKey account = service.register(email, password);

        assertThat(service.verify(email.toUpperCase(), password)).contains(account.id());
        assertThat(service.verify(email, password + "x")).isEmpty();
        assertThat(service.verify(email(), password)).isEmpty();

        // legacy account: e-mail hash but no password
        String legacyEmail = email();
        long legacy = legacyAccount();
        jdbc.update("UPDATE api_keys SET email_hash = ? WHERE id = ?", apiKeyService.hashEmail(legacyEmail), legacy);
        assertThat(service.verify(legacyEmail, password)).isEmpty();

        apiKeyService.revoke(account.id());
        assertThat(service.verify(email, password)).isEmpty();
    }

    @Test
    void changePasswordChecksCurrentStoresNewHashAndBumpsEpoch() {
        String email = email();
        String oldPassword = password();
        String newPassword = password();
        ApiKey account = service.register(email, oldPassword);
        assertThat(account.sessionEpoch()).isZero();

        assertThat(service.changePassword(account.id(), oldPassword + "x", newPassword)).isEmpty();
        assertThat(service.verify(email, oldPassword)).contains(account.id());

        Optional<Long> epoch = service.changePassword(account.id(), oldPassword, newPassword);

        assertThat(epoch).contains(1L);
        assertThat(service.verify(email, oldPassword)).isEmpty();
        assertThat(service.verify(email, newPassword)).contains(account.id());
        assertThat(service.changePassword(account.id(), newPassword, password())).contains(2L);
    }

    @Test
    void changePasswordRejectsPolicyViolationAndKeepsPassword() {
        String email = email();
        String password = password();
        ApiKey account = service.register(email, password);

        assertThatThrownBy(() -> service.changePassword(account.id(), password, "short"))
                .isInstanceOf(PasswordPolicyViolationException.class);

        assertThat(service.verify(email, password)).contains(account.id());
        assertThat(row(account.id()).get("session_epoch")).isNull();
    }

    @Test
    void issuedTokenIsPersistedOnlyAsSha256AndExpiresIn24Hours() {
        long id = legacyAccount();

        IssuedLink link = service.issueSetPasswordLink(id);

        assertThat(link.token()).hasSize(43);
        assertThat(link.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofHours(24)));
        assertThat(link.toString()).doesNotContain(link.token());
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT token_hash, expires_at FROM set_password_tokens WHERE api_key_id = ?", id);
        assertThat(rows).hasSize(1);
        assertThat(((String) rows.get(0).get("token_hash")).trim())
                .isEqualTo(AccountService.hashToken(link.token()))
                .isNotEqualTo(link.token())
                .matches("[0-9a-f]{64}");
        Integer clearText = jdbc.queryForObject(
                "SELECT count(*) FROM set_password_tokens WHERE token_hash = ?", Integer.class, link.token());
        assertThat(clearText).isZero();
    }

    @Test
    void issueForUnknownAccountOrAccountWithPasswordFails() {
        ApiKey withPassword = service.register(email(), password());

        assertThatThrownBy(() -> service.issueSetPasswordLink(withPassword.id()))
                .isInstanceOf(PasswordAlreadySetException.class);
        assertThatThrownBy(() -> service.issueSetPasswordLink(Long.MAX_VALUE))
                .isInstanceOf(KeyNotFoundException.class);
    }

    @Test
    void newLinkSupersedesTheEarlierOne() {
        long id = legacyAccount();
        String email = email();
        IssuedLink first = service.issueSetPasswordLink(id);
        IssuedLink second = service.issueSetPasswordLink(id);

        assertThat(service.redeem(first.token(), email, password()).status()).isEqualTo(RedeemStatus.INVALID_LINK);
        assertThat(service.redeem(second.token(), email, password()).status()).isEqualTo(RedeemStatus.REDEEMED);
    }

    @Test
    void tokenIsValidJustBefore24HoursAndInvalidAtExpiry() {
        String email = email();
        IssuedLink early = service.issueSetPasswordLink(legacyAccount());
        clock.advance(Duration.ofHours(24).minusSeconds(1));
        assertThat(service.redeem(early.token(), email, password()).status()).isEqualTo(RedeemStatus.REDEEMED);

        IssuedLink late = service.issueSetPasswordLink(legacyAccount());
        clock.advance(Duration.ofHours(24));
        long epochBefore = jdbc.queryForObject("SELECT count(*) FROM api_keys WHERE password_hash IS NOT NULL",
                Long.class);
        assertThat(service.redeem(late.token(), email(), password()).status()).isEqualTo(RedeemStatus.INVALID_LINK);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys WHERE password_hash IS NOT NULL", Long.class))
                .isEqualTo(epochBefore);
    }

    @Test
    void tokenIsSingleUse() {
        long id = legacyAccount();
        String email = email();
        String password = password();
        IssuedLink link = service.issueSetPasswordLink(id);

        assertThat(service.redeem(link.token(), email, password).status()).isEqualTo(RedeemStatus.REDEEMED);
        assertThat(service.redeem(link.token(), email, password()).status()).isEqualTo(RedeemStatus.INVALID_LINK);

        assertThat(service.verify(email, password)).contains(id);
        assertThat(row(id).get("session_epoch")).isEqualTo(1L);
    }

    @Test
    void malformedAndUnknownTokensAreInvalid() {
        assertThat(service.redeem("not-a-token", email(), password()).status()).isEqualTo(RedeemStatus.INVALID_LINK);
        assertThat(service.redeem(null, email(), password()).status()).isEqualTo(RedeemStatus.INVALID_LINK);
        assertThat(service.redeem(service.generateToken(), email(), password()).status())
                .isEqualTo(RedeemStatus.INVALID_LINK);
    }

    @Test
    void wrongEmailLeavesTheTokenValid() {
        long id = legacyAccount();
        String email = email();
        String password = password();
        IssuedLink first = service.issueSetPasswordLink(id);
        assertThat(service.redeem(first.token(), email, password).status()).isEqualTo(RedeemStatus.REDEEMED);
        // account now has an e-mail hash; give it a new link by clearing the password (operator-style reset)
        jdbc.update("UPDATE api_keys SET password_hash = NULL WHERE id = ?", id);
        IssuedLink second = service.issueSetPasswordLink(id);

        assertThat(service.redeem(second.token(), email(), password).status()).isEqualTo(RedeemStatus.EMAIL_MISMATCH);

        assertThat(row(id).get("password_hash")).isNull();
        assertThat(service.redeem(second.token(), email, password()).status()).isEqualTo(RedeemStatus.REDEEMED);
    }

    @Test
    void emailOfAnotherAccountLeavesTheTokenValid() {
        String taken = email();
        service.register(taken, password());
        long id = legacyAccount();
        IssuedLink link = service.issueSetPasswordLink(id);

        assertThat(service.redeem(link.token(), taken, password()).status()).isEqualTo(RedeemStatus.EMAIL_TAKEN);

        assertThat(service.redeem(link.token(), email(), password()).status()).isEqualTo(RedeemStatus.REDEEMED);
    }

    @Test
    void policyFailureLeavesTheTokenValid() {
        long id = legacyAccount();
        String email = email();
        IssuedLink link = service.issueSetPasswordLink(id);

        AccountService.RedeemResult result = service.redeem(link.token(), email, "short");

        assertThat(result.status()).isEqualTo(RedeemStatus.POLICY_VIOLATION);
        assertThat(result.violations()).isNotEmpty();
        assertThat(row(id).get("password_hash")).isNull();
        assertThat(service.redeem(link.token(), email, password()).status()).isEqualTo(RedeemStatus.REDEEMED);
    }

    @Test
    void legacyApiKeyStillAuthenticatesAfterThePasswordIsSet() {
        ApiKeyService.CreatedApiKey legacy = apiKeyService.create("legacy-owner", Role.CLIENT);
        String email = email();
        String password = password();
        IssuedLink link = service.issueSetPasswordLink(legacy.key().id());

        assertThat(service.redeem(link.token(), email, password).status()).isEqualTo(RedeemStatus.REDEEMED);

        assertThat(service.verify(email, password)).contains(legacy.key().id());
        assertThat(apiKeyService.authenticate(legacy.plaintext())).isPresent();
    }

    @Test
    void generatedTokensCarry256BitsOfDistinctRandomness() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 500; i++) {
            String token = service.generateToken();
            assertThat(token).matches("[A-Za-z0-9_-]{43}");
            assertThat(Base64.getUrlDecoder().decode(token)).hasSize(32);
            seen.add(token);
        }
        assertThat(seen).hasSize(500);
    }
}
