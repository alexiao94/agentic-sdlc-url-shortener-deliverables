ALTER TABLE api_keys ADD COLUMN password_hash VARCHAR(100) NULL;

ALTER TABLE api_keys ADD COLUMN session_epoch BIGINT NULL;

ALTER TABLE api_keys ALTER COLUMN key_hash DROP NOT NULL;

ALTER TABLE api_keys ADD CONSTRAINT ck_api_keys_credential
    CHECK (key_hash IS NOT NULL OR password_hash IS NOT NULL);

CREATE TABLE set_password_tokens (
    id          BIGSERIAL PRIMARY KEY,
    api_key_id  BIGINT                   NOT NULL REFERENCES api_keys (id),
    token_hash  CHAR(64)                 NOT NULL,
    expires_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    consumed_at TIMESTAMP WITH TIME ZONE NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT uq_set_password_tokens_hash UNIQUE (token_hash),
    CONSTRAINT ck_set_password_tokens_hash CHECK (token_hash ~ '^[0-9a-f]{64}$')
);

CREATE UNIQUE INDEX uq_set_password_tokens_active ON set_password_tokens (api_key_id)
    WHERE consumed_at IS NULL;
