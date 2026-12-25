package com.acme.shortener.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class BlockedDomainRepository {

    public record BlockedDomain(String domain, String reason, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;

    public BlockedDomainRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<BlockedDomain> findAll() {
        return jdbc.query("SELECT domain, reason, created_at FROM blocked_domains ORDER BY domain",
                (rs, i) -> new BlockedDomain(rs.getString("domain"), rs.getString("reason"),
                        rs.getTimestamp("created_at").toInstant()));
    }

    @Transactional
    public BlockedDomain upsert(String domain, String reason, Instant at) {
        int updated = jdbc.update("UPDATE blocked_domains SET reason = ? WHERE domain = ?", reason, domain);
        if (updated == 0) {
            jdbc.update("INSERT INTO blocked_domains (domain, reason, created_at) VALUES (?, ?, ?)",
                    domain, reason, Timestamp.from(at));
        }
        return new BlockedDomain(domain, reason, at);
    }

    public boolean delete(String domain) {
        return jdbc.update("DELETE FROM blocked_domains WHERE domain = ?", domain) == 1;
    }
}
