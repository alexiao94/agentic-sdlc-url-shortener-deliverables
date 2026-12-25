package com.acme.shortener.repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** set_password_tokens access with bind parameters only. Only the SHA-256 hex of a token is stored. */
@Repository
public class SetPasswordTokenRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public SetPasswordTokenRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Marks every unused token of the account as consumed (superseded). */
    public int invalidateActive(long apiKeyId, Instant now) {
        return jdbc.update(
                "UPDATE set_password_tokens SET consumed_at = :now "
                        + "WHERE api_key_id = :id AND consumed_at IS NULL",
                new MapSqlParameterSource().addValue("id", apiKeyId).addValue("now", utc(now)));
    }

    /** Inserts a token; a second active token for the account raises DuplicateKeyException. */
    public void insert(long apiKeyId, String tokenHash, Instant expiresAt) {
        jdbc.update(
                "INSERT INTO set_password_tokens (api_key_id, token_hash, expires_at) "
                        + "VALUES (:id, :hash, :expiresAt)",
                new MapSqlParameterSource().addValue("id", apiKeyId).addValue("hash", tokenHash)
                        .addValue("expiresAt", utc(expiresAt)));
    }

    /** Whether the token exists, is unused and unexpired (read only, does not consume it). */
    public boolean isActive(String tokenHash, Instant now) {
        List<Integer> found = jdbc.queryForList(
                "SELECT 1 FROM set_password_tokens "
                        + "WHERE token_hash = :hash AND consumed_at IS NULL AND expires_at > :now",
                new MapSqlParameterSource().addValue("hash", tokenHash).addValue("now", utc(now)),
                Integer.class);
        return !found.isEmpty();
    }

    /** Atomically consumes an unused, unexpired token; returns the account id, or empty. */
    public Optional<Long> consume(String tokenHash, Instant now) {
        List<Long> ids = jdbc.queryForList(
                "UPDATE set_password_tokens SET consumed_at = :now "
                        + "WHERE token_hash = :hash AND consumed_at IS NULL AND expires_at > :now "
                        + "RETURNING api_key_id",
                new MapSqlParameterSource().addValue("hash", tokenHash).addValue("now", utc(now)),
                Long.class);
        return ids.stream().findFirst();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
