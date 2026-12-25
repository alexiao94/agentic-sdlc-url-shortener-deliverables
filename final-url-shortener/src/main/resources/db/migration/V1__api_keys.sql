CREATE TABLE api_keys (
    id          BIGSERIAL PRIMARY KEY,
    key_hash    CHAR(64)                 NOT NULL,
    owner       VARCHAR(100)             NOT NULL,
    role        VARCHAR(16)              NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    revoked_at  TIMESTAMP WITH TIME ZONE NULL,
    CONSTRAINT uq_api_keys_key_hash UNIQUE (key_hash),
    CONSTRAINT ck_api_keys_role CHECK (role IN ('CLIENT', 'OPERATOR'))
);

CREATE INDEX ix_api_keys_owner ON api_keys (owner);
