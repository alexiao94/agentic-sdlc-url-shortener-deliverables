package com.acme.shortener.repository;

import com.acme.shortener.domain.ApiKey;
import com.acme.shortener.domain.Role;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** api_keys access with bind parameters only. Only the HMAC of a key is ever written or queried. */
@Repository
public class ApiKeyRepository {

    private static final String COLUMNS =
            "id, owner, role, created_at, revoked_at, COALESCE(session_epoch, 0) AS session_epoch";

    private static final RowMapper<ApiKey> ROW_MAPPER = ApiKeyRepository::mapRow;

    /** Sign-in data of an account; {@code passwordHash} is null for accounts without a password. */
    public record Credentials(long id, String passwordHash) {

        @Override
        public String toString() {
            return "Credentials[id=" + id + "]";
        }
    }

    private final NamedParameterJdbcTemplate jdbc;

    public ApiKeyRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a key by its hash; a duplicate hash raises DuplicateKeyException (unique constraint). */
    public ApiKey insert(String keyHash, String owner, Role role) {
        return insert(keyHash, owner, role, null);
    }

    /** Inserts a key with an optional email hash (unique when present); duplicates raise DuplicateKeyException. */
    public ApiKey insert(String keyHash, String owner, Role role, String emailHash) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("keyHash", keyHash)
                .addValue("owner", owner)
                .addValue("role", role.name())
                .addValue("emailHash", emailHash);
        return jdbc.queryForObject(
                "INSERT INTO api_keys (key_hash, owner, role, email_hash) "
                        + "VALUES (:keyHash, :owner, :role, :emailHash) RETURNING " + COLUMNS,
                params, ROW_MAPPER);
    }

    /**
     * Inserts a web account without an API key (key_hash NULL, role CLIENT). A duplicate e-mail hash raises
     * DuplicateKeyException.
     */
    public ApiKey insertWebAccount(String owner, String emailHash, String passwordHash) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("owner", owner)
                .addValue("role", Role.CLIENT.name())
                .addValue("emailHash", emailHash)
                .addValue("passwordHash", passwordHash);
        return jdbc.queryForObject(
                "INSERT INTO api_keys (key_hash, owner, role, email_hash, password_hash) "
                        + "VALUES (NULL, :owner, :role, :emailHash, :passwordHash) RETURNING " + COLUMNS,
                params, ROW_MAPPER);
    }

    /** Finds a non-revoked account by e-mail hash (served by the unique index on email_hash). */
    public Optional<Credentials> findCredentialsByEmailHash(String emailHash) {
        List<Credentials> found = jdbc.query(
                "SELECT id, password_hash FROM api_keys WHERE email_hash = :emailHash AND revoked_at IS NULL",
                Map.of("emailHash", emailHash),
                (rs, rowNum) -> new Credentials(rs.getLong("id"), rs.getString("password_hash")));
        return found.stream().findFirst();
    }

    /** Sign-in data by account id (primary key); empty when the account does not exist. */
    public Optional<Credentials> findCredentialsById(long id) {
        List<Credentials> found = jdbc.query(
                "SELECT id, password_hash FROM api_keys WHERE id = :id",
                Map.of("id", id),
                (rs, rowNum) -> new Credentials(rs.getLong("id"), rs.getString("password_hash")));
        return found.stream().findFirst();
    }

    /** Stores a new password hash. @return false when no such account exists */
    public boolean updatePassword(long id, String passwordHash) {
        return jdbc.update("UPDATE api_keys SET password_hash = :passwordHash WHERE id = :id",
                Map.of("passwordHash", passwordHash, "id", id)) > 0;
    }

    /** Increments the session epoch, which invalidates the account's web sessions. @return the new epoch */
    public Optional<Long> bumpSessionEpoch(long id) {
        List<Long> epochs = jdbc.queryForList(
                "UPDATE api_keys SET session_epoch = COALESCE(session_epoch, 0) + 1 WHERE id = :id "
                        + "RETURNING session_epoch",
                Map.of("id", id), Long.class);
        return epochs.stream().findFirst();
    }

    /** The account's e-mail hash, empty when the account is unknown or has none. */
    public Optional<String> findEmailHash(long id) {
        List<String> hashes = jdbc.queryForList(
                "SELECT email_hash FROM api_keys WHERE id = :id AND email_hash IS NOT NULL",
                Map.of("id", id), String.class);
        return hashes.stream().findFirst();
    }

    /**
     * Sets the e-mail hash when the account has none. A hash owned by another account raises
     * DuplicateKeyException.
     *
     * @return false when the account already has an e-mail hash (or does not exist)
     */
    public boolean setEmailHashIfAbsent(long id, String emailHash) {
        return jdbc.update("UPDATE api_keys SET email_hash = :emailHash WHERE id = :id AND email_hash IS NULL",
                Map.of("emailHash", emailHash, "id", id)) > 0;
    }

    /** Finds a non-revoked key by hash (served by the unique index on key_hash). */
    public Optional<ApiKey> findActiveByHash(String keyHash) {
        List<ApiKey> keys = jdbc.query(
                "SELECT " + COLUMNS + " FROM api_keys WHERE key_hash = :keyHash AND revoked_at IS NULL",
                Map.of("keyHash", keyHash), ROW_MAPPER);
        return keys.stream().findFirst();
    }

    /** Finds a non-revoked key by id (served by the primary key). */
    public Optional<ApiKey> findActiveById(long id) {
        List<ApiKey> keys = jdbc.query(
                "SELECT " + COLUMNS + " FROM api_keys WHERE id = :id AND revoked_at IS NULL",
                Map.of("id", id), ROW_MAPPER);
        return keys.stream().findFirst();
    }

    /**
     * Revokes a key. Idempotent: an already revoked key keeps its original revocation time.
     *
     * @return false when no key with that id exists
     */
    public boolean revoke(long id) {
        int updated = jdbc.update(
                "UPDATE api_keys SET revoked_at = COALESCE(revoked_at, now()) WHERE id = :id",
                Map.of("id", id));
        return updated > 0;
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM api_keys", Map.of(), Long.class);
        return count == null ? 0 : count;
    }

    private static ApiKey mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ApiKey(
                rs.getLong("id"),
                rs.getString("owner"),
                Role.valueOf(rs.getString("role")),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("revoked_at", OffsetDateTime.class)),
                rs.getLong("session_epoch"));
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
