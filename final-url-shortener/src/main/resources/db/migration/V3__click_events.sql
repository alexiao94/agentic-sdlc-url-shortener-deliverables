CREATE TABLE click_events (
    event_id         UUID                     PRIMARY KEY,
    link_id          BIGINT                   NOT NULL,
    occurred_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    referrer_domain  VARCHAR(253)             NOT NULL,
    device_class     VARCHAR(16)              NOT NULL,
    browser_class    VARCHAR(16)              NOT NULL,
    country          VARCHAR(7)               NOT NULL,
    visitor_hash     CHAR(64)                 NULL,
    CONSTRAINT fk_click_events_link FOREIGN KEY (link_id) REFERENCES links (id),
    CONSTRAINT ck_click_events_device CHECK (device_class IN ('desktop', 'mobile', 'tablet', 'bot', 'other')),
    CONSTRAINT ck_click_events_browser CHECK (browser_class IN ('chrome', 'firefox', 'safari', 'edge', 'other')),
    CONSTRAINT ck_click_events_country CHECK (country ~ '^([A-Z]{2}|unknown)$')
);

CREATE INDEX ix_click_events_link_occurred ON click_events (link_id, occurred_at);
