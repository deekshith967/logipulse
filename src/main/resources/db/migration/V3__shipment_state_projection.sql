-- Step 5: derived shipment state (see docs/design.md, ShipmentStateMachine).
-- All values are derived in Java from the shipment's event set and written by the ingestion
-- transaction under the shipment row lock. No DB defaults: NOT NULL columns are added without a
-- default on purpose, so this migration fails loudly if shipments already exist instead of
-- inventing a state for them (verified empty before applying: the compose DB was still at V1).
-- first_event_at / last_event_at are the existing first_occurred_at / last_occurred_at columns.

ALTER TABLE shipments
    ADD COLUMN state                varchar(20) NOT NULL,
    ADD COLUMN state_since          timestamptz,
    ADD COLUMN expected_delivery_at timestamptz,
    ADD COLUMN ignored_event_count  integer     NOT NULL;

ALTER TABLE shipments
    -- CANCELLED is a reserved terminal state: no event leads to it yet.
    ADD CONSTRAINT ck_shipments_state CHECK (state IN (
        'PENDING', 'LABEL_CREATED', 'IN_TRANSIT', 'OUT_FOR_DELIVERY', 'DELIVERY_FAILED',
        'EXCEPTION', 'RETURNING', 'DELIVERED', 'RETURNED', 'CANCELLED')),
    -- state_since is the occurred_at of the event that last changed the state; PENDING has none.
    ADD CONSTRAINT ck_shipments_state_since CHECK ((state = 'PENDING') = (state_since IS NULL)),
    -- Ignored events (invalid transitions, unknown types) are a subset of all events.
    ADD CONSTRAINT ck_shipments_ignored_count CHECK (ignored_event_count >= 0 AND ignored_event_count <= event_count);
