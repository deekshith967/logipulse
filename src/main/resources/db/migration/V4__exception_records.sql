-- Step 7: exception records and the exception-check work queue (see docs/design.md section 10).
-- As in V1-V3: every id, timestamp and counter comes from the application (injected Clock).
-- No DB defaults, no now().

-- Tenant-safe actor references: exception records point at (tenant_id, api key id), so an actor key
-- must belong to the record's tenant. id is already the primary key, so this can never fail on
-- existing data. API keys are never deleted (revocation sets revoked_at), and the actor foreign keys
-- below use NO ACTION, so a referenced key cannot be deleted: historical actors stay valid.
ALTER TABLE api_keys ADD CONSTRAINT uq_api_keys_tenant_id UNIQUE (tenant_id, id);

-- ---------------------------------------------------------------------------------------------
-- Exception records. The worker only opens them; status changes only through explicit API calls.
-- detection_key is the episode identity: STALLED 'T=<frontier>', LATE 'ETA=<eta>',
-- ANOMALY 'EVENT=<event id>'. details holds the rule inputs at detection time and is never rewritten.
-- condition_cleared_at is a historical, set-once hint; it is not a status change.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE exception_records (
    id                     uuid           NOT NULL,
    tenant_id              uuid           NOT NULL,
    shipment_id            uuid           NOT NULL,
    shipment_ref           varchar(100)   NOT NULL,
    exception_type         varchar(20)    NOT NULL,
    detection_key          varchar(100)   NOT NULL,
    details                jsonb          NOT NULL,
    status                 varchar(20)    NOT NULL,
    opened_at              timestamptz    NOT NULL,
    acknowledged_at        timestamptz,
    acknowledged_by_key_id uuid,
    resolved_at            timestamptz,
    resolved_by_key_id     uuid,
    resolution_note        varchar(1000),
    condition_cleared_at   timestamptz,
    CONSTRAINT pk_exception_records PRIMARY KEY (id),
    CONSTRAINT fk_exception_records_shipment FOREIGN KEY (tenant_id, shipment_id, shipment_ref)
        REFERENCES shipments (tenant_id, id, shipment_ref),
    CONSTRAINT fk_exception_ack_actor FOREIGN KEY (tenant_id, acknowledged_by_key_id)
        REFERENCES api_keys (tenant_id, id),
    CONSTRAINT fk_exception_resolve_actor FOREIGN KEY (tenant_id, resolved_by_key_id)
        REFERENCES api_keys (tenant_id, id),
    -- An episode is recorded at most once, ever (a resolved episode is never reopened).
    CONSTRAINT uq_exception_records_episode UNIQUE (tenant_id, shipment_id, exception_type, detection_key),
    CONSTRAINT ck_exception_type CHECK (exception_type IN ('STALLED', 'LATE', 'ANOMALY')),
    CONSTRAINT ck_exception_status CHECK (status IN ('OPEN', 'ACKNOWLEDGED', 'RESOLVED')),
    CONSTRAINT ck_exception_detection_key_not_blank CHECK (btrim(detection_key) <> ''),
    CONSTRAINT ck_exception_details_is_object CHECK (jsonb_typeof(details) = 'object'),
    -- Actor fields travel with their timestamps.
    CONSTRAINT ck_exception_ack_pair CHECK ((acknowledged_at IS NULL) = (acknowledged_by_key_id IS NULL)),
    CONSTRAINT ck_exception_resolve_triple CHECK (
        (resolved_at IS NULL) = (resolved_by_key_id IS NULL)
        AND (resolved_at IS NULL) = (resolution_note IS NULL)),
    CONSTRAINT ck_exception_note_not_blank CHECK (resolution_note IS NULL OR btrim(resolution_note) <> ''),
    -- Lifecycle: OPEN -> ACKNOWLEDGED -> RESOLVED, or OPEN -> RESOLVED (acknowledgement optional).
    CONSTRAINT ck_exception_lifecycle CHECK (
        (status = 'OPEN'         AND acknowledged_at IS NULL     AND resolved_at IS NULL)
        OR (status = 'ACKNOWLEDGED' AND acknowledged_at IS NOT NULL AND resolved_at IS NULL)
        OR (status = 'RESOLVED'     AND resolved_at IS NOT NULL)),
    CONSTRAINT ck_exception_times CHECK (
        (acknowledged_at IS NULL OR acknowledged_at >= opened_at)
        AND (resolved_at IS NULL OR resolved_at >= opened_at)
        AND (resolved_at IS NULL OR acknowledged_at IS NULL OR resolved_at >= acknowledged_at)
        AND (condition_cleared_at IS NULL OR condition_cleared_at >= opened_at))
);

-- At most one active (OPEN or ACKNOWLEDGED) STALLED and one active LATE record per shipment.
-- ANOMALY is not limited: one record per stored event.
CREATE UNIQUE INDEX uq_exception_records_one_active ON exception_records (tenant_id, shipment_id, exception_type)
    WHERE status IN ('OPEN', 'ACKNOWLEDGED') AND exception_type IN ('STALLED', 'LATE');

-- Tenant-scoped listing by status, newest first.
CREATE INDEX ix_exception_records_listing ON exception_records (tenant_id, status, opened_at);

-- ---------------------------------------------------------------------------------------------
-- Exception-check queue: one row per shipment, never deleted. due_at NULL = parked (nothing can
-- newly fire until something re-enqueues it). generation increases on every write (ingestion,
-- resolution, sweep, worker success, retry bookkeeping), so a stale retry can detect that the row
-- changed even when due_at did not. The evaluated_* watermark records the event count and rules
-- version last evaluated, for the reconciliation sweep.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE exception_checks (
    tenant_id               uuid          NOT NULL,
    shipment_id             uuid          NOT NULL,
    shipment_ref            varchar(100)  NOT NULL,
    due_at                  timestamptz,
    generation              bigint        NOT NULL,
    attempts                integer       NOT NULL,
    last_attempt_at         timestamptz,
    last_error              varchar(500),
    evaluated_event_count   integer,
    evaluated_rules_version integer,
    evaluated_at            timestamptz,
    CONSTRAINT pk_exception_checks PRIMARY KEY (tenant_id, shipment_id),
    CONSTRAINT fk_exception_checks_shipment FOREIGN KEY (tenant_id, shipment_id, shipment_ref)
        REFERENCES shipments (tenant_id, id, shipment_ref),
    CONSTRAINT ck_exception_checks_generation CHECK (generation >= 1),
    CONSTRAINT ck_exception_checks_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_exception_checks_watermark CHECK (
        (evaluated_event_count IS NULL) = (evaluated_rules_version IS NULL)
        AND (evaluated_event_count IS NULL) = (evaluated_at IS NULL)
        AND (evaluated_event_count IS NULL OR evaluated_event_count >= 0)
        AND (evaluated_rules_version IS NULL OR evaluated_rules_version >= 1))
);

-- Claim path: only due rows are indexed, in claim order.
CREATE INDEX ix_exception_checks_due ON exception_checks (due_at, tenant_id, shipment_id) WHERE due_at IS NOT NULL;
