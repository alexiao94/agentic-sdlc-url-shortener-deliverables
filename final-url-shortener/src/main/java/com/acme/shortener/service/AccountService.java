package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.error.EmailAlreadyRegisteredException;
import com.acme.shortener.error.KeyNotFoundException;
import com.acme.shortener.error.PasswordAlreadySetException;
import com.acme.shortener.repository.ApiKeyRepository;
import com.acme.shortener.repository.ApiKeyRepository.Credentials;
import com.acme.shortener.repository.SetPasswordTokenRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Web accounts: registration, password verification and change, and single-use set-password links.
 * Logs only account ids and outcomes, never passwords, hashes, e-mails or tokens.
 */
@Service
public class AccountService {

    static final String EMAIL_CONSTRAINT = "uq_api_keys_email_hash";
    static final String TOKEN_HASH_CONSTRAINT = "uq_set_password_tokens_hash";
    static final String ACTIVE_TOKEN_INDEX = "uq_set_password_tokens_active";
    private static final int TOKEN_BYTES = 32;
    private static final int MAX_ISSUE_ATTEMPTS = 3;
    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder TOKEN_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private static final Logger log = LoggerFactory.getLogger(AccountService.class);

    /** The password breaks the policy; carries user-facing messages only. */
    public static class PasswordPolicyViolationException extends RuntimeException {

        private final transient List<String> violations;

        public PasswordPolicyViolationException(List<String> violations) {
            super("Password policy violated");
            this.violations = List.copyOf(violations);
        }

        public List<String> getViolations() {
            return violations;
        }
    }

    /** A freshly issued link token (shown once) and its expiry. */
    public record IssuedLink(String token, Instant expiresAt) {

        @Override
        public String toString() {
            return "IssuedLink[token=***, expiresAt=" + expiresAt + "]";
        }
    }

    /** Result of {@link #redeem}. */
    public enum RedeemStatus {
        /** Password set, token consumed. */
        REDEEMED,
        /** Unknown, malformed, used or expired token. */
        INVALID_LINK,
        /** The password breaks the policy (token stays valid). */
        POLICY_VIOLATION,
        /** The e-mail does not match the account's (token stays valid). */
        EMAIL_MISMATCH,
        /** The e-mail already belongs to another account (token stays valid). */
        EMAIL_TAKEN
    }

    public record RedeemResult(RedeemStatus status, List<String> violations) {

        static RedeemResult of(RedeemStatus status) {
            return new RedeemResult(status, List.of());
        }
    }

    /** Internal: aborts the redeem transaction so the token stays unused. */
    private static final class RedeemAbort extends RuntimeException {

        private final transient RedeemStatus status;

        RedeemAbort(RedeemStatus status) {
            super(status.name(), null, false, false);
            this.status = status;
        }
    }

    private final ApiKeyRepository accounts;
    private final SetPasswordTokenRepository tokens;
    private final ApiKeyService apiKeyService;
    private final PasswordPolicy policy;
    private final PasswordHasher hasher;
    private final ShortenerProperties properties;
    private final Clock clock;
    private final TransactionTemplate tx;

    public AccountService(ApiKeyRepository accounts, SetPasswordTokenRepository tokens, ApiKeyService apiKeyService,
            PasswordPolicy policy, PasswordHasher hasher, ShortenerProperties properties, Clock clock,
            PlatformTransactionManager transactionManager) {
        this.accounts = accounts;
        this.tokens = tokens;
        this.apiKeyService = apiKeyService;
        this.policy = policy;
        this.hasher = hasher;
        this.properties = properties;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * Creates a key-less web account. Duplicates are settled by the unique e-mail constraint.
     *
     * @throws PasswordPolicyViolationException when the policy is broken
     * @throws EmailAlreadyRegisteredException when the e-mail is taken
     */
    public ApiKey register(String email, String password) {
        List<String> violations = policy.validate(password, email);
        if (!violations.isEmpty()) {
            throw new PasswordPolicyViolationException(violations);
        }
        String emailHash = apiKeyService.hashEmail(email);
        String owner = "web-" + emailHash.substring(0, 12);
        String passwordHash = hasher.hash(password);
        try {
            ApiKey account = accounts.insertWebAccount(owner, emailHash, passwordHash);
            log.info("Registered web account id={}", account.id());
            return account;
        } catch (DuplicateKeyException ex) {
            if (violates(ex, EMAIL_CONSTRAINT)) {
                log.info("Registration rejected: duplicate e-mail");
                throw new EmailAlreadyRegisteredException();
            }
            throw ex;
        }
    }

    /** Always performs exactly one bcrypt comparison. @return the account id when the credentials match */
    public Optional<Long> verify(String email, String password) {
        Optional<Credentials> found = (email == null || email.isBlank())
                ? Optional.empty()
                : accounts.findCredentialsByEmailHash(apiKeyService.hashEmail(email));
        boolean ok;
        if (found.isPresent() && found.get().passwordHash() != null && password != null) {
            ok = hasher.matches(password, found.get().passwordHash());
        } else {
            ok = hasher.matchesDummy(password);
        }
        if (ok) {
            return Optional.of(found.get().id());
        }
        return Optional.empty();
    }

    /**
     * Changes the password after checking the current one, and bumps the session epoch.
     *
     * @return the new session epoch, or empty when the current password is wrong
     * @throws PasswordPolicyViolationException when the new password breaks the policy
     */
    public Optional<Long> changePassword(long accountId, String currentPassword, String newPassword) {
        Optional<Credentials> found = accounts.findCredentialsById(accountId);
        boolean ok;
        if (found.isPresent() && found.get().passwordHash() != null && currentPassword != null) {
            ok = hasher.matches(currentPassword, found.get().passwordHash());
        } else {
            ok = hasher.matchesDummy(currentPassword);
        }
        if (!ok) {
            log.info("Password change rejected for account id={}: wrong current password", accountId);
            return Optional.empty();
        }
        List<String> violations = policy.validate(newPassword, null);
        if (!violations.isEmpty()) {
            throw new PasswordPolicyViolationException(violations);
        }
        String newHash = hasher.hash(newPassword);
        Optional<Long> epoch = tx.execute(status -> {
            accounts.updatePassword(accountId, newHash);
            return accounts.bumpSessionEpoch(accountId);
        });
        log.info("Password changed for account id={}", accountId);
        return epoch;
    }

    /**
     * Issues a set-password link token for an account without a password; an earlier unused token is
     * invalidated in the same transaction.
     *
     * @throws KeyNotFoundException when the account does not exist
     * @throws PasswordAlreadySetException when the account already has a password
     */
    public IssuedLink issueSetPasswordLink(long accountId) {
        Credentials account = accounts.findCredentialsById(accountId).orElseThrow(KeyNotFoundException::new);
        if (account.passwordHash() != null) {
            throw new PasswordAlreadySetException();
        }
        for (int attempt = 1; ; attempt++) {
            String token = generateToken();
            String tokenHash = hashToken(token);
            Instant now = clock.instant();
            Instant expiresAt = now.plus(properties.auth().setPasswordLinkTtl());
            try {
                tx.executeWithoutResult(status -> {
                    tokens.invalidateActive(accountId, now);
                    tokens.insert(accountId, tokenHash, expiresAt);
                });
                log.info("Issued set-password link for account id={}", accountId);
                return new IssuedLink(token, expiresAt);
            } catch (DuplicateKeyException ex) {
                if (attempt >= MAX_ISSUE_ATTEMPTS) {
                    throw ex;
                }
            }
        }
    }

    /**
     * Redeems a set-password token: sets the password, sets or checks the e-mail hash and bumps the session
     * epoch, all in one transaction. A policy failure, e-mail mismatch or e-mail conflict leaves the token valid.
     */
    public RedeemResult redeem(String token, String email, String password) {
        List<String> violations = policy.validate(password, email);
        if (!violations.isEmpty()) {
            return new RedeemResult(RedeemStatus.POLICY_VIOLATION, List.copyOf(violations));
        }
        if (token == null || !TOKEN_FORMAT.matcher(token).matches() || email == null || email.isBlank()) {
            return RedeemResult.of(RedeemStatus.INVALID_LINK);
        }
        String tokenHash = hashToken(token);
        String emailHash = apiKeyService.hashEmail(email);
        Instant now = clock.instant();
        try {
            Long accountId = tx.execute(status -> {
                Optional<Long> consumed = tokens.consume(tokenHash, now);
                if (consumed.isEmpty()) {
                    throw new RedeemAbort(RedeemStatus.INVALID_LINK);
                }
                long id = consumed.get();
                try {
                    if (!accounts.setEmailHashIfAbsent(id, emailHash)) {
                        Optional<String> existing = accounts.findEmailHash(id);
                        if (existing.isEmpty() || !existing.get().equals(emailHash)) {
                            throw new RedeemAbort(RedeemStatus.EMAIL_MISMATCH);
                        }
                    }
                } catch (DuplicateKeyException ex) {
                    if (violates(ex, EMAIL_CONSTRAINT)) {
                        throw new RedeemAbort(RedeemStatus.EMAIL_TAKEN);
                    }
                    throw ex;
                }
                accounts.updatePassword(id, hasher.hash(password));
                accounts.bumpSessionEpoch(id);
                return id;
            });
            log.info("Set-password link redeemed for account id={}", accountId);
            return RedeemResult.of(RedeemStatus.REDEEMED);
        } catch (RedeemAbort abort) {
            log.info("Set-password link not redeemed: {}", abort.status);
            return RedeemResult.of(abort.status);
        }
    }

    /** 32 bytes from SecureRandom, base64url without padding (43 characters, 256 bits). */
    String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return TOKEN_ENCODER.encodeToString(bytes);
    }

    /** Lower-case hex SHA-256 of the token (64 characters). */
    static String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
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
}
