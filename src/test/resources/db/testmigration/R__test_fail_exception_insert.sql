-- TEST ONLY. Loaded via the "it" profile, never in production.
-- Makes the exception worker's record insert fail inside its evaluation transaction (Tx A) for shipments
-- whose ref starts with 'FAIL-', so tests can prove the rollback and the separate retry bookkeeping.
CREATE OR REPLACE FUNCTION test_fail_exception_insert() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'test-induced exception record insert failure';
END;
$$;

DROP TRIGGER IF EXISTS trg_test_fail_exception_insert ON exception_records;
CREATE TRIGGER trg_test_fail_exception_insert
    BEFORE INSERT ON exception_records
    FOR EACH ROW
    WHEN (NEW.shipment_ref LIKE 'FAIL-%')
    EXECUTE FUNCTION test_fail_exception_insert();
