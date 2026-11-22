-- Step 4: tenant-scoped shipments, append-only tracking events, idempotency records.
-- As in V1: every id and timestamp comes from the application (injected Clock). No DB defaults,
-- no now(). A missing value must fail, not be silently filled.

-- ---------------------------------------------------------------------------------------------
-- Shipments. Created by the first event for an unknown shipment_ref. The event_count /
-- first_occurred_at / last_occurred_at columns are a projection recomputed from events.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE shipments (
    id                 uuid          NOT NULL,
    tenant_id          uuid          NOT NULL,
    shipment_ref       varchar(100)  NOT NULL,
    created_at         timestamptz   NOT NULL,
    updated_at         timestamptz   NOT NULL,
    event_count        integer       NOT NULL,
    first_occurred_at  timestamptz,
    last_occurred_at   timestamptz,
    CONSTRAINT pk_shipments PRIMARY KEY (id),
    CONSTRAINT fk_shipments_tenant FOREIGN KEY (tenant_id) REFERENCES tenants (id),
    -- Shipment identity is per tenant: two tenants may use the same ref.
    CONSTRAINT uq_shipments_tenant_ref UNIQUE (tenant_id, shipment_ref),
    -- Target of the composite FK from events (ties tenant, shipment and ref together).
    CONSTRAINT uq_shipments_tenant_id_ref UNIQUE (tenant_id, id, shipment_ref),
    CONSTRAINT ck_shipments_ref_not_blank CHECK (btrim(shipment_ref) <> ''),
    CONSTRAINT ck_shipments_event_count CHECK (event_count >= 0),
    CONSTRAINT ck_shipments_updated_after_created CHECK (updated_at >= created_at),
    CONSTRAINT ck_shipments_occurred_range CHECK (
        (event_count = 0 AND first_occurred_at IS NULL AND last_occurred_at IS NULL)
        OR (event_count > 0 AND first_occurred_at IS NOT NULL AND last_occurred_at >= first_occurred_at))
);

-- ---------------------------------------------------------------------------------------------
-- Tracking events: immutable, append-only.
-- payload holds canonical JSON (see CanonicalJson); payload_sha256 = SHA-256 of that text.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE events (
    id              uuid          NOT NULL,
    tenant_id       uuid          NOT NULL,
    shipment_id     uuid          NOT NULL,
    shipment_ref    varchar(100)  NOT NULL,
    event_type      varchar(50)   NOT NULL,
    occurred_at     timestamptz   NOT NULL,
    received_at     timestamptz   NOT NULL,
    location        varchar(200),
    payload         jsonb         NOT NULL,
    payload_sha256  bytea         NOT NULL,
    CONSTRAINT pk_events PRIMARY KEY (id),
    -- Composite, tenant-scoped FK: an event can only reference a shipment of its own tenant,
    -- and its denormalised shipment_ref must match that shipment.
    CONSTRAINT fk_events_shipment FOREIGN KEY (tenant_id, shipment_id, shipment_ref)
        REFERENCES shipments (tenant_id, id, shipment_ref),
    -- Semantic duplicate detection. NULLS NOT DISTINCT so two otherwise identical events
    -- without a location are duplicates too (PostgreSQL 15+).
    CONSTRAINT uq_events_natural UNIQUE NULLS NOT DISTINCT
        (tenant_id, shipment_id, event_type, occurred_at, location, payload_sha256),
    CONSTRAINT ck_events_type_format CHECK (event_type ~ '^[A-Z][A-Z0-9_]{0,49}$'),
    CONSTRAINT ck_events_location_not_blank CHECK (location IS NULL OR btrim(location) <> ''),
    CONSTRAINT ck_events_payload_hash_len CHECK (octet_length(payload_sha256) = 32),
    CONSTRAINT ck_events_payload_is_object CHECK (jsonb_typeof(payload) = 'object')
);

-- Per-shipment history in time order (projection, later the fold/replay).
CREATE INDEX ix_events_shipment_occurred ON events (tenant_id, shipment_id, occurred_at);

-- Append-only: rows can be inserted, never updated or deleted.
-- (TRUNCATE is a table-owner maintenance operation and is not blocked; production should run the
-- application as a non-owner role without TRUNCATE privilege.)
CREATE FUNCTION events_reject_modification() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'events is append-only: % is not allowed', TG_OP
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

CREATE TRIGGER trg_events_append_only
    BEFORE UPDATE OR DELETE ON events
    FOR EACH ROW EXECUTE FUNCTION events_reject_modification();

-- ---------------------------------------------------------------------------------------------
-- Idempotency records, scoped by tenant. A row is claimed (inserted) and completed (response
-- stored) inside the same transaction as the event inserts, so committed rows always carry a
-- response; the nullable response columns exist only within that transaction.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE idempotency_keys (
    tenant_id        uuid          NOT NULL,
    idempotency_key  varchar(255)  NOT NULL,
    request_sha256   bytea         NOT NULL,
    created_at       timestamptz   NOT NULL,
    response_status  smallint,
    response_body    jsonb,
    CONSTRAINT pk_idempotency_keys PRIMARY KEY (tenant_id, idempotency_key),
    CONSTRAINT fk_idempotency_keys_tenant FOREIGN KEY (tenant_id) REFERENCES tenants (id),
    CONSTRAINT ck_idempotency_request_hash_len CHECK (octet_length(request_sha256) = 32),
    CONSTRAINT ck_idempotency_response_complete CHECK ((response_status IS NULL) = (response_body IS NULL))
);
