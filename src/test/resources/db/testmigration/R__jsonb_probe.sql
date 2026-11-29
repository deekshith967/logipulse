-- TEST ONLY. Loaded via the "it" profile, never in production.
-- Probe table for verifying Hibernate <-> PostgreSQL jsonb mapping.
CREATE TABLE jsonb_probe (
    id          uuid  NOT NULL,
    doc         jsonb,
    attributes  jsonb,
    CONSTRAINT pk_jsonb_probe PRIMARY KEY (id)
);
