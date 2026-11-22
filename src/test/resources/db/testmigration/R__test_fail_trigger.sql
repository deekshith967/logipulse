-- TEST ONLY. Loaded via the "it" profile, never in production.
-- Makes an event insert fail mid-transaction when its payload contains {"__test_fail_insert": true},
-- so tests can prove that a failure rolls back the whole ingestion (idempotency claim, shipments,
-- earlier events in the same request).
CREATE OR REPLACE FUNCTION test_fail_event_insert() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'test-induced event insert failure';
END;
$$;

DROP TRIGGER IF EXISTS trg_test_fail_event_insert ON events;
CREATE TRIGGER trg_test_fail_event_insert
    BEFORE INSERT ON events
    FOR EACH ROW
    WHEN (NEW.payload @> '{"__test_fail_insert": true}'::jsonb)
    EXECUTE FUNCTION test_fail_event_insert();
