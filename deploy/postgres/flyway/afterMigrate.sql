-- Flyway callback: runs as logipulse_owner after every migrate (each backend start), so tables added by future
-- migrations get the same grants. It changes privileges only, never data or schema, and is safe to run repeatedly.
-- Mounted into the backend container by deploy/compose.yaml; the migrations themselves stay in the application.

-- The running application reads, inserts and updates. It never deletes, and TRUNCATE/DDL stay with the owner.
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA public TO logipulse_app;

-- Events are append-only (a trigger also rejects UPDATE and DELETE).
REVOKE UPDATE ON events FROM logipulse_app;

-- The migration history belongs to Flyway alone.
REVOKE ALL ON flyway_schema_history FROM logipulse_app;
