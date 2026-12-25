-- FEAT-77 link expiry. Additive and nullable only, so v1.0.0 keeps working against
-- this schema: rolling the application back needs no down-migration.
ALTER TABLE links ADD COLUMN expires_at TIMESTAMP;
ALTER TABLE links ADD COLUMN max_clicks BIGINT;
-- Only maintained for links with max_clicks; uncapped links never pay for a write on redirect.
ALTER TABLE links ADD COLUMN capped_clicks BIGINT DEFAULT 0 NOT NULL;
