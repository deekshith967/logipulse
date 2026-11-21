# Progress

## Done
- Step 0: folder structure, schema, state-transition table agreed.
- Step 1: Flyway V1 (tenants, api_keys), docker-compose (postgres:17), .env/.env.example.
  JVM runs in UTC (Surefire argLine + spring-boot:run) because Windows IST maps to the
  legacy "Asia/Calcutta" zone, which PostgreSQL 17 rejects.
- Step 2: Testcontainers foundation + Hibernate 7.2 jsonb verified with Jackson 3.
  - `support.PostgresIntegrationTest` base class: one postgres:17 container per run
    (shared Spring context), profile `it`.
  - `FlywayMigrationTest`: PG 17, V1 applied, nothing pending, V1 tables/constraints.
  - `JsonbMappingTest` (10 tests): nested objects, arrays, nulls, exact BigDecimal,
    Long.MAX_VALUE, Instant; stored as structured jsonb (jsonb_typeof, @>, numeric casts);
    Java null -> SQL NULL; updates flushed.
  - Test-only probe table via `src/test/resources/db/testmigration/R__jsonb_probe.sql`.

## Next
- Step 3: awaiting approval.

## Decisions
- Package-by-feature; pure-Java state machine with no Spring dependencies.
- API keys: random 32 bytes, SHA-256 hash stored, no Spring Security (no new dependency).
- All ids/timestamps from the app and the injected Clock; no DB now()/defaults.
- Fold order: (occurred_at, rank, type ordinal, location nulls first, canonical payload).
  Never received_at or id. Same order for expected_delivery_at.
- First event for an unknown shipment_ref creates it: INSERT ... ON CONFLICT DO NOTHING,
  then SELECT ... FOR UPDATE.
- Test isolation: fresh tenant per test; TRUNCATE for cross-tenant worker tests.
- Replay asOf filters on occurred_at, under /v1. Tenants/keys via bootstrap-profile runner.
- No auto-resolve of exceptions. jqwik to be tried later; seeded JUnit tests until then.
- Pending OK: add payload_sha256 to events natural key (V2).
- JSON in Hibernate goes through `persistence.Jackson3JsonFormatMapper` (Spring Boot's
  Jackson 3 JsonMapper). Hibernate 7.2 only ships a Jackson 2 mapper and would silently use
  the Jackson 2 databind that flyway-core pulls in; a test asserts the Jackson 3 mapper.
  JdbcClient stays the fallback if Hibernate json mapping ever proves unreliable.
- jsonb values: use typed records (BigDecimal) for exact numbers; untyped Map reads
  decimals back as Double.
- Open: persisted JSON currently shares the HTTP JsonMapper config. Before canonical
  payloads/hashing (V2 events), decide whether persistence needs its own pinned mapper.
- Test-only schema lives in `db/testmigration` as repeatable (R__) scripts, loaded only by
  the `it` profile, so it never takes a production version number.
