-- Step 12 (audit C5): indexes for the tenant-scoped listings. See docs/design.md section 15.
-- Measured on PostgreSQL 17 with 1M shipments / 330k exception records in one tenant: the default
-- listings went from a full-tenant sequential scan plus sort (~120 ms, deep pages spilling to disk) to
-- an index scan (< 1 ms for the first pages). No existing index is changed or dropped.
--
-- Plain CREATE INDEX inside Flyway's transaction: it blocks writes to the table while it builds (about
-- 0.5 s per million shipments on a laptop). For much larger production tables, build the same indexes
-- with CREATE INDEX CONCURRENTLY in a separate non-transactional migration instead.

-- Shipment listing in the default order (created_at desc, read backward; the shipment_ref COLLATE "C"
-- tie-breaker is applied by an incremental sort), createdFrom/createdTo ranges, and state-filtered
-- listings. created_at never changes, so this adds no cost to the shipment updates made by ingestion.
CREATE INDEX ix_shipments_tenant_created ON shipments (tenant_id, created_at);

-- Exception listing for status=ALL and status=RESOLVED, newest first. opened_at never changes.
-- (ix_exception_records_listing, ordered by status first, cannot order a multi-status listing.)
CREATE INDEX ix_exception_records_tenant_opened ON exception_records (tenant_id, opened_at);

-- The default exception listing (status=ACTIVE = OPEN and ACKNOWLEDGED) and its count. Partial: a
-- record leaves this index when it is resolved.
CREATE INDEX ix_exception_records_active_opened ON exception_records (tenant_id, opened_at)
    WHERE status IN ('OPEN', 'ACKNOWLEDGED');
