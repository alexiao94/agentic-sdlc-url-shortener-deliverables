ALTER TABLE api_keys ADD COLUMN email_hash CHAR(64) NULL;

ALTER TABLE api_keys ADD CONSTRAINT uq_api_keys_email_hash UNIQUE (email_hash);

ALTER TABLE api_keys ADD CONSTRAINT ck_api_keys_email_hash
    CHECK (email_hash IS NULL OR email_hash ~ '^[0-9a-f]{64}$');
