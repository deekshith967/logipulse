-- TEST ONLY. Loaded via the "it" profile, never in production.
-- Lets tests make the exception worker's evaluation transaction (Tx A) fail for chosen shipment refs with a
-- chosen SQLState, and stop failing again by deleting the row. Fires only on the worker's successful-
-- completion write (the only UPDATE that sets evaluated_at), so ingestion's enqueue and the worker's
-- separate failure bookkeeping (Tx B) are never affected.
--   P0001 (raise_exception) -> row-specific failure
--   53300 (too_many_connections), 08006, 57P01 ... -> infrastructure failure
CREATE TABLE IF NOT EXISTS test_worker_failures (
    shipment_ref varchar(100) PRIMARY KEY,
    sqlstate     char(5)      NOT NULL
);

CREATE OR REPLACE FUNCTION test_worker_failure() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    failure_state char(5);
BEGIN
    SELECT f.sqlstate INTO failure_state FROM test_worker_failures f WHERE f.shipment_ref = NEW.shipment_ref;
    IF FOUND THEN
        RAISE EXCEPTION 'test-induced worker failure' USING ERRCODE = failure_state;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_test_worker_failure ON exception_checks;
CREATE TRIGGER trg_test_worker_failure
    BEFORE UPDATE OF evaluated_at ON exception_checks
    FOR EACH ROW
    EXECUTE FUNCTION test_worker_failure();
