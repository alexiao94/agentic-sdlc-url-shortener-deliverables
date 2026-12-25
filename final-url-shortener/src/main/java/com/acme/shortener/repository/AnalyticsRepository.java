package com.acme.shortener.repository;

import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Read access to the pre-aggregated click_daily_stats table, with bind parameters only. */
@Repository
public class AnalyticsRepository {

    /**
     * One grouped query over the (link_id, day) prefix of the primary key. The grouping sets return
     * per-value sums over the whole range (day is NULL) and per-day sums of each dimension (value is NULL).
     */
    private static final String STATS_SQL =
            "SELECT dimension, value, day, SUM(count) AS total_count FROM click_daily_stats "
                    + "WHERE link_id = :linkId AND day >= :from AND day <= :to "
                    + "GROUP BY GROUPING SETS ((dimension, value), (dimension, day))";

    private final NamedParameterJdbcTemplate jdbc;

    public AnalyticsRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Aggregated rows for one link and an inclusive UTC day range. */
    public List<StatRow> aggregate(long linkId, LocalDate from, LocalDate to) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("linkId", linkId)
                .addValue("from", from)
                .addValue("to", to);
        return jdbc.query(STATS_SQL, params, (rs, rowNum) -> new StatRow(
                rs.getString("dimension"),
                rs.getString("value"),
                rs.getObject("day", LocalDate.class),
                rs.getLong("total_count")));
    }

    /**
     * One aggregated row: either a per-value sum over the range ({@code day == null}) or a per-day sum of a
     * dimension ({@code value == null}).
     */
    public record StatRow(String dimension, String value, LocalDate day, long count) {
    }
}
