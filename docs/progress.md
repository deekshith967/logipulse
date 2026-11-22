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
- Step 3: multi-tenant API-key authentication (no schema change; V1 already sufficient).
  - Key format `lp_<8 hex>_<43 base64url>`: 32-byte secret from SecureRandom; the 11-char
    `key_prefix` (`lp_` + 4 separate random bytes) is non-secret and reveals no secret bits.
    SHA-256 of the whole key stored in `key_hash`; plaintext returned once, never stored/logged.
  - `ApiKeyAuthenticationFilter` on `/v1/*`, header `X-API-Key`. Missing, duplicated,
    malformed, unknown and revoked keys all get one identical 401 problem+json response.
    `/actuator/health` stays open.
  - `TenantContext` (ThreadLocal, opened only by the filter in try-with-resources, so always
    cleared). Code reads it via `requireTenantId()` and passes the id explicitly.
  - Endpoints: `GET /v1/tenant`; `GET/POST /v1/api-keys`; `GET/DELETE /v1/api-keys/{id}`
    (DELETE revokes, idempotent). Other tenants' ids behave exactly like unknown ids (404).
  - Tenant creation: `bootstrap` profile runner (no web server), prints the key once to stdout.
  - Tests: 66 total (format, services, HTTP auth, isolation, context, bootstrap) with
    a `MutableClock` replacing the Clock bean, reset before every test.

## Next
- Step 4: awaiting approval.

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
- Tenant isolation convention (applies to shipments/events next): services take
  `UUID tenantId` as an explicit first argument taken from `TenantContext`, never from request
  input; repositories expose only tenant-scoped queries (no unscoped findById/findAll).
  The single cross-tenant query is `ApiKeyRepository.findByHash`, used only to authenticate.
  Cross-tenant ids return 404, not 403. New tenant-owned tables carry `tenant_id` and their
  lookups/unique keys include it.
- Repositories are small EntityManager classes, not Spring Data interfaces: app-assigned ids
  persist without merge's extra SELECT, and no global finders are exposed by default.
- TenantContext is thread-bound; async work must receive the tenant id as an argument.
