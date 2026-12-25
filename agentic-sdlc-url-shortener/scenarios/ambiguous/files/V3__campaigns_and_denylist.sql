-- FEAT-81 campaign attribution and FEAT-82 destination denylist. Additive only.
ALTER TABLE clicks ADD COLUMN utm_source VARCHAR(100);
ALTER TABLE clicks ADD COLUMN utm_medium VARCHAR(100);
ALTER TABLE clicks ADD COLUMN utm_campaign VARCHAR(100);
CREATE INDEX idx_clicks_code_campaign ON clicks (code, utm_campaign);

CREATE TABLE blocked_domains (
    domain      VARCHAR(253)  NOT NULL PRIMARY KEY,
    reason      VARCHAR(500)  NOT NULL,
    created_at  TIMESTAMP     NOT NULL
);
