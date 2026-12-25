package com.acme.shortener.repository;

import com.acme.shortener.domain.Link;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** links access with bind parameters only. Code uniqueness is enforced by the uq_links_code constraint. */
@Repository
public class LinkRepository {

    private static final String COLUMNS =
            "id, code, target_url, owner_key_id, custom_alias, expires_at, created_at, deleted_at";

    private static final RowMapper<Link> ROW_MAPPER = LinkRepository::mapRow;

    private final NamedParameterJdbcTemplate jdbc;

    public LinkRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a link. A code already used by any link (including deleted or expired ones) raises
     * {@link org.springframework.dao.DuplicateKeyException} from the unique constraint.
     */
    public Link insert(String code, String targetUrl, long ownerKeyId, boolean customAlias, Instant expiresAt) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("code", code)
                .addValue("targetUrl", targetUrl)
                .addValue("ownerKeyId", ownerKeyId)
                .addValue("customAlias", customAlias)
                .addValue("expiresAt", toOffset(expiresAt));
        return jdbc.queryForObject(
                "INSERT INTO links (code, target_url, owner_key_id, custom_alias, expires_at) "
                        + "VALUES (:code, :targetUrl, :ownerKeyId, :customAlias, :expiresAt) RETURNING " + COLUMNS,
                params, ROW_MAPPER);
    }

    /** A non-deleted link with this code owned by this key (expired links are included). */
    public Optional<Link> findOwnedByCode(String code, long ownerKeyId) {
        List<Link> links = jdbc.query(
                "SELECT " + COLUMNS + " FROM links "
                        + "WHERE code = :code AND owner_key_id = :ownerKeyId AND deleted_at IS NULL",
                Map.of("code", code, "ownerKeyId", ownerKeyId), ROW_MAPPER);
        return links.stream().findFirst();
    }

    /** A non-deleted link with this code, for redirects (expiry is decided by the caller). */
    public Optional<Link> findActiveByCode(String code) {
        List<Link> links = jdbc.query(
                "SELECT " + COLUMNS + " FROM links WHERE code = :code AND deleted_at IS NULL",
                Map.of("code", code), ROW_MAPPER);
        return links.stream().findFirst();
    }

    /**
     * Soft-deletes a link owned by this key. The code stays reserved.
     *
     * @return false when there is no such non-deleted link for this owner
     */
    public boolean softDelete(String code, long ownerKeyId) {
        int updated = jdbc.update(
                "UPDATE links SET deleted_at = now() "
                        + "WHERE code = :code AND owner_key_id = :ownerKeyId AND deleted_at IS NULL",
                Map.of("code", code, "ownerKeyId", ownerKeyId));
        return updated > 0;
    }

    /** Sum of the daily 'total' counters of a link (served by the click_daily_stats primary key). */
    public long totalClicks(long linkId) {
        Long total = jdbc.queryForObject(
                "SELECT COALESCE(SUM(count), 0) FROM click_daily_stats "
                        + "WHERE link_id = :linkId AND dimension = 'total'",
                Map.of("linkId", linkId), Long.class);
        return total == null ? 0 : total;
    }

    private static Link mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new Link(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getString("target_url"),
                rs.getLong("owner_key_id"),
                rs.getBoolean("custom_alias"),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("deleted_at", OffsetDateTime.class)));
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime toOffset(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }
}
