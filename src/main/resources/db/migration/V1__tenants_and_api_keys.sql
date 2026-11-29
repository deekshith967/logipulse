-- All ids and timestamps are supplied by the application (injected Clock).
-- No DB defaults on purpose: a missing value must fail, not be silently filled.

CREATE TABLE tenants (
    id          uuid         NOT NULL,
    name        varchar(200) NOT NULL,
    created_at  timestamptz  NOT NULL,
    CONSTRAINT pk_tenants PRIMARY KEY (id),
    CONSTRAINT ck_tenants_name_not_blank CHECK (btrim(name) <> '')
);

CREATE TABLE api_keys (
    id          uuid         NOT NULL,
    tenant_id   uuid         NOT NULL,
    key_prefix  varchar(16)  NOT NULL,   -- non-secret identifier, safe to log
    key_hash    bytea        NOT NULL,   -- SHA-256 of the full key, never the key itself
    label       varchar(100) NOT NULL,
    created_at  timestamptz  NOT NULL,
    revoked_at  timestamptz,
    CONSTRAINT pk_api_keys PRIMARY KEY (id),
    CONSTRAINT fk_api_keys_tenant FOREIGN KEY (tenant_id) REFERENCES tenants (id),
    CONSTRAINT uq_api_keys_hash UNIQUE (key_hash),
    CONSTRAINT ck_api_keys_hash_len CHECK (octet_length(key_hash) = 32),
    CONSTRAINT ck_api_keys_revoked_after_created
        CHECK (revoked_at IS NULL OR revoked_at >= created_at)
);

CREATE INDEX ix_api_keys_tenant ON api_keys (tenant_id);
