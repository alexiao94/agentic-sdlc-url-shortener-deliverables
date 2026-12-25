package com.acme.shortener.repository;

import com.acme.shortener.domain.ClickEvent;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;

/**
 * Writes click events and their daily aggregates. One statement inserts the batch into click_events with
 * {@code ON CONFLICT (event_id) DO NOTHING RETURNING} and upserts click_daily_stats only for the rows that were
 * actually inserted, so redelivered events are never counted twice. The batch is passed as bound arrays; the
 * SQL text is constant.
 */
@Repository
public class ClickRepository {

    /**
     * The link id is resolved from the code (unique and never reused); an event whose code has no link is
     * skipped. Days are UTC.
     */
    static final String INSERT_BATCH_SQL = """
            WITH input AS (
                SELECT CAST(e.event_id AS uuid) AS event_id,
                       e.code,
                       CAST(NULLIF(e.link_id, '') AS bigint) AS link_id,
                       CAST(e.occurred_at AS timestamptz) AS occurred_at,
                       e.referrer_domain, e.device_class, e.browser_class, e.country,
                       NULLIF(e.visitor_hash, '') AS visitor_hash
                FROM unnest(CAST(? AS text[]), CAST(? AS text[]), CAST(? AS text[]), CAST(? AS text[]),
                            CAST(? AS text[]), CAST(? AS text[]), CAST(? AS text[]), CAST(? AS text[]),
                            CAST(? AS text[]))
                     AS e(event_id, code, link_id, occurred_at, referrer_domain, device_class, browser_class,
                          country, visitor_hash)
            ),
            inserted AS (
                INSERT INTO click_events (event_id, link_id, occurred_at, referrer_domain, device_class,
                                          browser_class, country, visitor_hash)
                SELECT DISTINCT ON (i.event_id)
                       i.event_id, l.id, i.occurred_at, i.referrer_domain, i.device_class, i.browser_class,
                       i.country, i.visitor_hash
                FROM input i
                JOIN links l ON l.code = i.code AND (i.link_id IS NULL OR i.link_id = l.id)
                ORDER BY i.event_id
                ON CONFLICT (event_id) DO NOTHING
                RETURNING link_id, occurred_at, referrer_domain, device_class, browser_class, country
            ),
            dims AS (
                SELECT ins.link_id, CAST(ins.occurred_at AT TIME ZONE 'UTC' AS date) AS day, d.dimension, d.value
                FROM inserted ins
                CROSS JOIN LATERAL (VALUES ('total', 'total'),
                                           ('referrer', ins.referrer_domain),
                                           ('device', ins.device_class),
                                           ('browser', ins.browser_class),
                                           ('country', ins.country)) AS d(dimension, value)
            ),
            upserted AS (
                INSERT INTO click_daily_stats (link_id, day, dimension, value, count)
                SELECT link_id, day, dimension, value, COUNT(*) FROM dims
                GROUP BY link_id, day, dimension, value
                ON CONFLICT (link_id, day, dimension, value)
                DO UPDATE SET count = click_daily_stats.count + EXCLUDED.count
                RETURNING 1
            )
            SELECT (SELECT COUNT(*) FROM inserted) AS inserted_count
            """;

    private static final ResultSetExtractor<Long> COUNT = rs -> rs.next() ? rs.getLong("inserted_count") : 0L;

    private final JdbcTemplate jdbc;

    public ClickRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the events idempotently and aggregates the newly inserted ones, in one statement.
     *
     * @return the number of events actually inserted (duplicates and unknown codes are not counted)
     */
    public int insertBatch(List<ClickEvent> events) {
        if (events.isEmpty()) {
            return 0;
        }
        int n = events.size();
        String[][] columns = new String[9][n];
        for (int i = 0; i < n; i++) {
            ClickEvent e = events.get(i);
            columns[0][i] = e.eventId().toString();
            columns[1][i] = e.code();
            columns[2][i] = e.linkId() == null ? "" : e.linkId().toString();
            columns[3][i] = e.occurredAt().toString();
            columns[4][i] = e.dimensions().referrerDomain();
            columns[5][i] = e.dimensions().deviceClass();
            columns[6][i] = e.dimensions().browserClass();
            columns[7][i] = e.dimensions().country();
            columns[8][i] = e.visitorHash();
        }
        Long inserted = jdbc.query((Connection con) -> {
            PreparedStatement ps = con.prepareStatement(INSERT_BATCH_SQL);
            for (int c = 0; c < columns.length; c++) {
                ps.setArray(c + 1, con.createArrayOf("text", columns[c]));
            }
            return ps;
        }, COUNT);
        return inserted == null ? 0 : inserted.intValue();
    }
}
