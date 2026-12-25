CREATE TABLE click_daily_stats (
    link_id    BIGINT       NOT NULL,
    day        DATE         NOT NULL,
    dimension  VARCHAR(16)  NOT NULL,
    value      VARCHAR(253) NOT NULL,
    count      BIGINT       NOT NULL,
    CONSTRAINT pk_click_daily_stats PRIMARY KEY (link_id, day, dimension, value),
    CONSTRAINT fk_click_daily_stats_link FOREIGN KEY (link_id) REFERENCES links (id),
    CONSTRAINT ck_click_daily_stats_dimension CHECK (dimension IN ('total', 'referrer', 'device', 'browser', 'country')),
    CONSTRAINT ck_click_daily_stats_count CHECK (count >= 0)
);
