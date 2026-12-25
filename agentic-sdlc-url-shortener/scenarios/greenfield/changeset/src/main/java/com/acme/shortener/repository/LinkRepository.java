package com.acme.shortener.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import com.acme.shortener.domain.Link;
import com.acme.shortener.domain.LinkStats;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * All SQL lives here, with bound parameters only. Portable SQL (no vendor
 * functions) so H2 can be swapped for Postgres by configuration alone.
 */
@Repository
public class LinkRepository {

    private final JdbcTemplate jdbc;

    public LinkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @throws DuplicateKeyException if the code is already taken */
    public Link insert(String code, String url, Instant createdAt) {
        jdbc.update("INSERT INTO links (code, url, created_at) VALUES (?, ?, ?)",
                code, url, Timestamp.from(createdAt));
        return new Link(code, url, createdAt, false);
    }

    public Optional<Link> find(String code) {
        return jdbc.query("SELECT code, url, created_at, disabled FROM links WHERE code = ?",
                LinkRepository::mapLink, code).stream().findFirst();
    }

    /** @return true if an active link was disabled */
    public boolean disable(String code) {
        return jdbc.update("UPDATE links SET disabled = TRUE WHERE code = ? AND disabled = FALSE", code) == 1;
    }

    public void recordClick(String code, Instant at, String referrerHost, String visitorId) {
        LocalDate day = at.atZone(ZoneOffset.UTC).toLocalDate();
        jdbc.update("INSERT INTO clicks (code, clicked_at, click_day, referrer_host, visitor_id) VALUES (?, ?, ?, ?, ?)",
                code, Timestamp.from(at), java.sql.Date.valueOf(day), referrerHost, visitorId);
    }

    @Transactional(readOnly = true)
    public LinkStats stats(String code) {
        var totals = jdbc.queryForMap(
                "SELECT COUNT(*) AS total, COUNT(DISTINCT visitor_id) AS uniques, MAX(clicked_at) AS last_at "
                        + "FROM clicks WHERE code = ?", code);
        List<LinkStats.DailyClicks> byDay = jdbc.query(
                "SELECT click_day, COUNT(*) AS n FROM clicks WHERE code = ? GROUP BY click_day ORDER BY click_day",
                (rs, i) -> new LinkStats.DailyClicks(rs.getDate("click_day").toLocalDate().toString(), rs.getLong("n")),
                code);
        List<LinkStats.ReferrerClicks> referrers = jdbc.query(
                "SELECT COALESCE(referrer_host, '(direct)') AS host, COUNT(*) AS n FROM clicks WHERE code = ? "
                        + "GROUP BY COALESCE(referrer_host, '(direct)') ORDER BY n DESC, host FETCH FIRST 10 ROWS ONLY",
                (rs, i) -> new LinkStats.ReferrerClicks(rs.getString("host"), rs.getLong("n")),
                code);
        Object last = totals.get("LAST_AT");
        return new LinkStats(code,
                ((Number) totals.get("TOTAL")).longValue(),
                ((Number) totals.get("UNIQUES")).longValue(),
                last == null ? null : ((Timestamp) last).toInstant(),
                byDay, referrers);
    }

    private static Link mapLink(ResultSet rs, int row) throws SQLException {
        return new Link(rs.getString("code"), rs.getString("url"),
                rs.getTimestamp("created_at").toInstant(), rs.getBoolean("disabled"));
    }
}
