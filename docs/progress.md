# Progress

## Done
- Step 0: folder structure, schema, state-transition table agreed.
- Step 1: Flyway V1 (tenants, api_keys), docker-compose (postgres:17), .env/.env.example.

## Next
- Step 2: Testcontainers (postgres:17) base test + verify Hibernate 7.2 jsonb mapping
  with Jackson 3; fall back to JdbcClient if it fails.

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
