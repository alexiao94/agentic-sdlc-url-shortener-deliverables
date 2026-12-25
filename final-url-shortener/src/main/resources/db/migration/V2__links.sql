CREATE TABLE links (
    id            BIGSERIAL PRIMARY KEY,
    code          VARCHAR(32)              NOT NULL,
    target_url    VARCHAR(2048)            NOT NULL,
    owner_key_id  BIGINT                   NOT NULL,
    custom_alias  BOOLEAN                  NOT NULL DEFAULT false,
    expires_at    TIMESTAMP WITH TIME ZONE NULL,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    deleted_at    TIMESTAMP WITH TIME ZONE NULL,
    CONSTRAINT uq_links_code UNIQUE (code),
    CONSTRAINT ck_links_code CHECK (code ~ '^[A-Za-z0-9_-]{3,32}$'),
    CONSTRAINT ck_links_target_url CHECK (target_url ~* '^https?://'),
    CONSTRAINT fk_links_owner_key FOREIGN KEY (owner_key_id) REFERENCES api_keys (id)
);

CREATE INDEX ix_links_owner_key_id ON links (owner_key_id);
