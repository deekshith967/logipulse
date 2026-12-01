# LogiPulse

Multi-tenant shipment visibility and exception management: a backend (Java 17, Spring Boot 4, PostgreSQL 17) and a
web dashboard (React, TypeScript) in [`frontend/`](frontend/README.md).

## The problem

Carriers report tracking events late, out of order, duplicated, and sometimes contradictory. A shipment
system that simply applies events in arrival order ends up with wrong states (a "delivered" parcel that
moves back to "in transit"), double-counted events and silent data loss. Operations teams also need to know
which shipments are stuck, late or receiving nonsensical scans, without alert floods.

LogiPulse treats the event log as the source of truth:

- events are stored **once** (idempotent, semantically de-duplicated) and **never modified**;
- shipment state is **derived deterministically** from the full event set by event time, so the same set
  of events always gives the same state, whatever order they arrived in;
- the state at any past instant can be **replayed** from the log;
- a background worker turns derived conditions into **exception records** that people acknowledge and
  resolve explicitly.

## Features

- **Multi-tenancy and API keys**: every request is authenticated with a tenant API key (`X-API-Key`); every
  query is scoped to that tenant; another tenant's data is indistinguishable from data that does not exist.
  Keys are 32 random bytes, stored only as SHA-256, shown once, revocable.
- **Idempotent batch ingestion** (`POST /v1/events`): `Idempotency-Key` per request (replayed responses,
  409 on reuse with a different body, safe under concurrency); semantic duplicate detection on a natural key
  that includes the SHA-256 of the **canonical JSON** payload (key order, whitespace and numeric spelling do
  not matter); append-only event table enforced by database triggers.
- **Deterministic shipment state engine**: a pure-Java state machine (no Spring/JPA/HTTP) with an explicit
  transition table, deterministic fold order, protection of terminal states against late events, return
  handling, ETA tracking, and anomaly detection for events that cannot apply.
- **Read API**: shipment listing (filters, paging, deterministic sorting), details, immutable timeline,
  summary aggregates, and **historical replay** (`/state?asOf=`).
- **Exception management**: STALLED, LATE and ANOMALY detection by a concurrent-safe worker
  (`FOR UPDATE SKIP LOCKED`), one record per episode, explicit acknowledge / resolve lifecycle, never
  auto-resolved.
- **Web dashboard** ([`frontend/`](frontend/README.md)): overview, shipment list and details (timeline, events
  that were not applied, time travel), exception handling (acknowledge, resolve), analytics and API-key
  management, over the same public `/v1` API. The API key is entered at runtime and kept only in that browser
  tab.
- **Quality**: backend integration tests against a real PostgreSQL 17 (Testcontainers), including seeded
  property-based tests, concurrency tests and mutation checks; frontend tests (Vitest, Testing Library) against
  a mock API; both run in GitHub Actions CI on every push and pull request. Current counts are recorded in
  [docs/progress.md](docs/progress.md).

## Architecture

```mermaid
flowchart LR
    Dashboard["Dashboard (browser)<br/>React, X-API-Key"] --> Proxy["Same-origin proxy<br/>Vite dev server or reverse proxy"]
    Proxy --> Filter
    Client["API client<br/>X-API-Key"] --> Filter["ApiKeyAuthenticationFilter<br/>/v1/* → TenantContext"]
    Filter --> Ingest["EventController<br/>POST /v1/events"]
    Filter --> Reads["Shipment / Timeline / Replay<br/>controllers"]
    Filter --> ExApi["ExceptionController<br/>list / acknowledge / resolve"]

    Ingest --> IngestSvc["EventIngestionService<br/>one transaction"]
    IngestSvc --> Canon["CanonicalJson<br/>canonical payload + SHA-256"]
    IngestSvc --> SM["ShipmentStateMachine<br/>(pure Java)"]
    Reads --> SM
    Worker["ExceptionWorker<br/>@Scheduled, SKIP LOCKED"] --> Rules["ExceptionRules<br/>(pure Java)"]
    Rules --> SM

    subgraph PG["PostgreSQL 17 (Flyway V1–V5)"]
        T[(tenants, api_keys)]
        E[(events<br/>append-only)]
        S[(shipments<br/>derived projection)]
        I[(idempotency_keys)]
        X[(exception_records)]
        Q[(exception_checks<br/>work queue)]
    end

    IngestSvc --> E & S & I & Q
    Reads --> S & E
    Worker --> Q & X
    Worker -. reads .-> E & S
    ExApi --> X & Q
```

- **Package by feature**: `apikey`, `auth`, `tenant`, `tenancy`, `bootstrap`, `event`, `shipment`,
  `shipment.state` (pure domain), `exceptions`, `exceptions.rules` (pure domain), `exceptions.queue`,
  `idempotency`, plus `common` (Clock, SQL time binding) and `persistence` (Jackson 3 JSON mapping for
  Hibernate).
- **One ingestion transaction**: claim the idempotency key → create/lock shipments in sorted order
  (`INSERT … ON CONFLICT DO NOTHING` + `SELECT … FOR UPDATE`) → insert events
  (`ON CONFLICT ON CONSTRAINT uq_events_natural DO NOTHING`) → re-derive each changed shipment from **all**
  its stored events under its row lock → enqueue it for exception evaluation → store the response.
- **Derived, never edited**: the `shipments` columns (state, state_since, expected delivery, counts) are a
  projection written only by ingestion; reads return it as stored; replay re-derives it on demand.
- **Exception worker**: one shipment per transaction; it claims a due queue row with
  `FOR UPDATE SKIP LOCKED`, share-locks the shipment (`FOR SHARE SKIP LOCKED`), evaluates the pure rules and
  opens records with `ON CONFLICT DO NOTHING`. It never waits on rows held by others, so it cannot deadlock
  with ingestion or the API; any number of instances can run.
- **Dashboard**: a separate single-page app in [`frontend/`](frontend/README.md) that uses only the public
  `/v1` API. The backend has no CORS support, so the browser reaches the API on the page's own origin: through
  the Vite proxy in development, or a reverse proxy in production.

Full specification: [docs/design.md](docs/design.md). Decisions and history: [docs/progress.md](docs/progress.md).

## Technology stack

**Backend:** Java 17 · Spring Boot 4.0.10 (Spring MVC, JDBC/JPA) · Hibernate 7.2 · Jackson 3 · PostgreSQL 17 ·
Flyway 11 · Testcontainers 2 · JUnit 6 / AssertJ · Maven (wrapper) · Docker Compose (local database and the
full stack) · Caddy 2 (web server in the deployment stack) · GitHub Actions. No Spring Security, message broker
or cache.

**Dashboard:** React 19 · TypeScript 6 · Vite 8 · Tailwind CSS 4 · React Router 7 · TanStack Query 5 ·
Recharts 3 · Vitest 5 + Testing Library + MSW · ESLint 10 (exact versions in `frontend/package.json`).

## Getting started

### Prerequisites

- JDK 17
- Docker (Docker Desktop on Windows/macOS): needed for the local database and for the tests
- No Maven installation needed: use the wrapper (`./mvnw`, or `.\mvnw.cmd` on Windows)
- For the dashboard only: Node.js 22 (>= 22.13, see `frontend/.nvmrc`) and npm 10

### Environment configuration

Copy the example and set your own values. `.env` is git-ignored and never committed.

```powershell
Copy-Item .env.example .env
```

| Variable | Default | Purpose |
|---|---|---|
| `POSTGRES_DB` | `logipulse` | Database name |
| `POSTGRES_USER` | `logipulse` | Database user |
| `POSTGRES_PASSWORD` | (required) | Database password |
| `POSTGRES_PORT` | `5433` | Host port (avoids a local PostgreSQL on 5432) |

The application reads the same `.env` (`spring.config.import=optional:file:.env[.properties]`) to connect to
`jdbc:postgresql://localhost:${POSTGRES_PORT}/${POSTGRES_DB}`. The JVM runs in UTC (configured in `pom.xml`).

Optional exception thresholds (`logipulse.exceptions.*`, see design.md §10), e.g.
`logipulse.exceptions.stalled.in-transit=36h`, `logipulse.exceptions.late-grace=30m`,
`logipulse.exceptions.worker.enabled=false`.

### Database (Docker Compose)

```powershell
docker compose up -d
docker compose ps
```

PostgreSQL 17 with a named volume (`pgdata`). Flyway applies the migrations when the application starts.

### Run the application

```powershell
.\mvnw.cmd spring-boot:run
```

Health check: `GET http://localhost:8080/actuator/health` (no API key needed).

### Create a tenant and its first API key

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=bootstrap" "-Dspring-boot.run.arguments=--tenant-name=Acme --key-label=initial"
```

The one-shot `bootstrap` profile creates the tenant and key in one transaction, prints the key **once** to
standard output (never to the log), and exits. Store it: only its SHA-256 hash is kept. Run it once per tenant:
every run creates a new tenant (tenant names are not unique). Further keys are created through the API or the
dashboard.

### Run the dashboard

With the backend running on port 8080, in a second terminal:

```powershell
cd frontend
npm ci
npm run dev
```

Open `http://localhost:5173/settings/connection`, paste the API key and select **Connect**. The key is checked
against the API, then kept only in that browser tab (memory and session storage); every other tab connects
separately. The Vite dev server forwards `/v1` and `/actuator/health` to `http://localhost:8080`, so the API is
reached on the page's own origin (the backend has no CORS support). Details, commands and production serving:
[frontend/README.md](frontend/README.md).

### Add demo data (optional)

To see the dashboard with realistic data, add a small demo set to an existing tenant on your local backend:

```powershell
.\scripts\seed-demo-data.ps1 -DryRun   # shows what would be sent; sends nothing, needs no key
.\scripts\seed-demo-data.ps1
```

It asks for the tenant's API key (hidden), shows the tenant and what it will add, and sends nothing until you type
`yes`. It adds 10 shipments (`DEMO-1001` to `DEMO-1010`) with 30 tracking events dated relative to the current hour,
covering seven of the ten states; within about a minute the exception worker opens 4 exceptions (2 STALLED, 1 LATE,
1 ANOMALY), and the script verifies all of it with read-only requests.

- It needs a tenant and key that already exist (see above); it never creates tenants.
- Only `http://localhost`, `127.0.0.1` or `[::1]` backends are accepted (`-BaseUrl`, default port 8080).
- The key is never printed, saved or logged; only its prefix is shown.
- Re-running is safe: if the demo shipments already exist, nothing is sent. `-RefPrefix DEMO2-` adds a second,
  independent set.
- Tracking events cannot be deleted, so the data stays in that tenant: use a tenant meant for demos.
- The expected exceptions assume the default thresholds and a running exception worker.

If your execution policy blocks local scripts, run it as
`powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\seed-demo-data.ps1` (this applies to that run only).

## Deployment

`deploy/compose.yaml` runs the whole product in Docker: PostgreSQL, the backend and a Caddy web server that serves
the dashboard and forwards the API on the same origin, with security headers and a strict Content Security Policy.
Only the web server is published (`http://localhost:8088` by default), and the backend connects as a restricted
database role (no DELETE, TRUNCATE or DDL); migrations run as a separate owner role.

```powershell
Copy-Item deploy/.env.example deploy/.env   # then set the passwords in deploy/.env
docker compose -f deploy/compose.yaml up -d --build --wait
docker compose -f deploy/compose.yaml run --rm backend --spring.profiles.active=bootstrap --tenant-name=Acme --key-label=initial
```

Settings, HTTPS, database roles, upgrades, backups and known limits: [docs/deployment.md](docs/deployment.md).

## Authentication

Send the key on every `/v1/*` request:

```
X-API-Key: lp_1a2b3c4d_kN3w...43 base64url characters...
```

Missing, malformed, unknown, duplicated and revoked keys all receive the same response:

```http
HTTP/1.1 401
WWW-Authenticate: ApiKey header="X-API-Key"
Content-Type: application/problem+json

{"type":"about:blank","title":"Unauthorized","status":401,"detail":"A valid API key is required in the X-API-Key header."}
```

Keys can be issued (rotation) and revoked by the tenant itself: `POST /v1/api-keys {"label":"ci"}` (the
response is the only one that ever contains the plaintext key) and `DELETE /v1/api-keys/{id}`.

Revoking returns 204, also when the key was already revoked. A tenant may revoke the key it is calling with, but
never its last active key: that returns 409 and the key keeps working, because no request could ever get a new
key afterwards. Revocations for one tenant are serialised by a row lock on the tenant, so two concurrent
revocations cannot both succeed and leave it without a key.

```http
HTTP/1.1 409
Content-Type: application/problem+json

{"type":"about:blank","title":"Conflict","status":409,"detail":"This is the tenant's last active API key. Create another key before revoking it.","instance":"/v1/api-keys/{id}"}
```

## API

All errors are RFC 9457 `application/problem+json`. Another tenant's resource always returns the same 404 as
a missing one. Query parameters are validated strictly: unknown or repeated parameters are rejected.

| Route | Purpose |
|---|---|
| `GET /v1/tenant` | The authenticated tenant |
| `GET`, `POST /v1/api-keys`; `GET`, `DELETE /v1/api-keys/{id}` | List, issue, inspect, revoke API keys |
| `POST /v1/events` | Idempotent batch ingestion (max 100 events) |
| `GET /v1/shipments` | List: `state`, `shipmentRef`, `createdFrom/To`, `updatedFrom/To`, `sort`, `page`, `size` |
| `GET /v1/shipments/summary` | Counts by state and other aggregates |
| `GET /v1/shipments/{ref}` | Current projection |
| `GET /v1/shipments/{ref}/timeline` | Immutable events in fold order |
| `GET /v1/shipments/{ref}/state?asOf=` | Historical state |
| `GET /v1/exceptions`, `GET /v1/exceptions/{id}` | Exception records |
| `POST /v1/exceptions/{id}/acknowledge`, `POST /v1/exceptions/{id}/resolve` | Exception lifecycle |

### Ingest events

```bash
curl -X POST http://localhost:8080/v1/events \
  -H "X-API-Key: $LOGIPULSE_KEY" -H "Idempotency-Key: batch-2026-09-01-0001" \
  -H "Content-Type: application/json" \
  -d '{"events":[
        {"shipmentRef":"SHP-100","eventType":"PICKED_UP","occurredAt":"2026-09-01T09:00:00Z","location":"BLR"},
        {"shipmentRef":"SHP-100","eventType":"OUT_FOR_DELIVERY","occurredAt":"2026-09-01T12:00:00Z",
         "payload":{"estimatedDeliveryAt":"2026-09-01T18:00:00+05:30"}}]}'
```

```json
{"receivedAt":"2026-09-01T12:05:00Z","created":2,"duplicates":0,"shipmentsCreated":1,
 "events":[{"index":0,"status":"CREATED","eventId":"…","shipmentId":"…","shipmentRef":"SHP-100","payloadSha256":"…"},
           {"index":1,"status":"CREATED","eventId":"…","shipmentId":"…","shipmentRef":"SHP-100","payloadSha256":"…"}]}
```

Repeating the same request with the same `Idempotency-Key` returns the original status and a
semantically identical JSON body (same fields and values, including the original `receivedAt`) with
`Idempotent-Replayed: true`. The body is stored as `jsonb`, so key order and whitespace may differ from
the first response's bytes. A different body with that key returns 409. Supported event types:
`ETA_UPDATED`, `LABEL_CREATED`, `PICKED_UP`, `ARRIVED_AT_FACILITY`, `DEPARTED_FACILITY`, `IN_TRANSIT`,
`OUT_FOR_DELIVERY`, `DELIVERY_ATTEMPTED`, `EXCEPTION`, `RETURN_INITIATED`, `DELIVERED`, `RETURNED`.
`occurredAt` (and `payload.estimatedDeliveryAt`) must be ISO-8601 **with an offset**, at most microsecond
precision.

### Shipment details

```bash
curl -H "X-API-Key: $LOGIPULSE_KEY" http://localhost:8080/v1/shipments/SHP-100
```

```json
{"shipmentId":"…","shipmentRef":"SHP-100","state":"OUT_FOR_DELIVERY","stateSince":"2026-09-01T12:00:00Z",
 "expectedDeliveryAt":"2026-09-01T12:30:00Z","firstOccurredAt":"2026-09-01T09:00:00Z",
 "lastOccurredAt":"2026-09-01T12:00:00Z","eventCount":2,"ignoredEventCount":0,
 "createdAt":"2026-09-01T12:05:00Z","updatedAt":"2026-09-01T12:05:00Z"}
```

### Listing

```bash
curl -H "X-API-Key: $LOGIPULSE_KEY" "http://localhost:8080/v1/shipments?state=DELIVERED&sort=updatedAt,desc&size=50"
```

Returns `{"content":[…],"page":0,"size":50,"totalElements":…,"totalPages":…,"sort":"updatedAt,desc"}`.
Sort fields: `createdAt` (default, desc), `updatedAt`, `stateSince`, `lastOccurredAt`,
`expectedDeliveryAt`, `shipmentRef`; ties are always broken by `shipmentRef`, so pages are stable.

### Historical replay

```bash
curl -H "X-API-Key: $LOGIPULSE_KEY" "http://localhost:8080/v1/shipments/SHP-100/state?asOf=2026-09-01T10:00:00Z"
```

```json
{"shipmentId":"…","shipmentRef":"SHP-100","asOf":"2026-09-01T10:00:00Z","state":"IN_TRANSIT",
 "stateSince":"2026-09-01T09:00:00Z","expectedDeliveryAt":null,"firstOccurredAt":"2026-09-01T09:00:00Z",
 "lastOccurredAt":"2026-09-01T09:00:00Z","eventCount":1,"ignoredEventCount":0,"totalEventCount":2,"eventsAfterAsOf":1}
```

Replay runs the same state machine over the events with `occurred_at <= asOf` (inclusive, to the
microsecond). It uses **event time**: an event received later but occurring before `asOf` is included, so
replay answers "what was the state at that moment, given everything we know now". Before the first event
the state is `PENDING` with no events; at or after the last event it equals the current projection.
`asOf` needs an offset; encode `+` as `%2B`. Replay is strictly read-only.

### Exceptions

```bash
curl -H "X-API-Key: $LOGIPULSE_KEY" "http://localhost:8080/v1/exceptions?status=ACTIVE"
curl -X POST -H "X-API-Key: $LOGIPULSE_KEY" http://localhost:8080/v1/exceptions/{id}/acknowledge
curl -X POST -H "X-API-Key: $LOGIPULSE_KEY" -H "Content-Type: application/json" \
     -d '{"resolutionNote":"carrier confirmed new ETA"}' http://localhost:8080/v1/exceptions/{id}/resolve
```

```json
{"id":"…","shipmentId":"…","shipmentRef":"SHP-100","type":"LATE","detectionKey":"ETA=2026-09-01T12:30:00.000000Z",
 "status":"RESOLVED","details":{"state":"OUT_FOR_DELIVERY","expectedDeliveryAt":"2026-09-01T12:30:00.000000Z","grace":"PT1H"},
 "openedAt":"…","acknowledgedAt":"…","acknowledgedBy":{"keyId":"…","keyPrefix":"lp_1a2b3c4d"},
 "resolvedAt":"…","resolvedBy":{"keyId":"…","keyPrefix":"lp_1a2b3c4d"},"resolutionNote":"carrier confirmed new ETA",
 "conditionClearedAt":null}
```

## Exception management

| Type | Opens when | Episode (one record each) |
|---|---|---|
| `STALLED` | no event (by event time) for longer than the state's threshold | the latest event instant |
| `LATE` | the expected delivery time plus grace has passed and the shipment is not delivered, returning or terminal | the ETA value |
| `ANOMALY` | a stored event the state machine could not apply (invalid transition, after a terminal state, delivery during a return, unknown type, invalid ETA) | the event (one record per event, for its lifetime) |

Default STALLED thresholds: 72h PENDING / LABEL_CREATED, 48h IN_TRANSIT / DELIVERY_FAILED, 12h
OUT_FOR_DELIVERY, 24h EXCEPTION, 120h RETURNING; LATE grace 60 min. All configurable.

- **Lifecycle**: OPEN → ACKNOWLEDGED → RESOLVED (or OPEN → RESOLVED), only through the API, with the acting
  API key recorded. Records are **never resolved automatically**; when a condition stops holding, the
  worker sets `conditionClearedAt` once as a hint.
- **No alert floods**: at most one active STALLED and one active LATE per shipment; a resolved episode is
  never reopened; a new episode blocked by an active record opens after that record is resolved.
- **Scheduling**: ingestion and resolution enqueue shipments; each queue row is due at the next time a rule
  could fire. The worker runs every `logipulse.exceptions.worker.fixed-delay` (default 10 s) and drains due
  work batch after batch for up to `logipulse.exceptions.worker.max-run-duration` (default 50 s), returning
  as soon as nothing is due; on shutdown it finishes the shipment in progress and stops. A reconciliation
  sweep runs daily (03:00 UTC) and at startup and re-enqueues only shipments whose queue entry is missing or
  stale (new events not yet evaluated, a rules upgrade, or changed thresholds), never healthy ones.
- **Failures**: a shipment whose evaluation fails is retried with exponential backoff (2, 4, 8, 16 minutes)
  without blocking other shipments, and is **parked** after `logipulse.exceptions.worker.max-attempts`
  (default 5) failures. Database or connection problems charge no attempts; the worker stops the cycle after
  3 of them in a row and tries again on the next one. New events for a parked shipment retry it with a
  fresh budget; the sweep never retries parked shipments.

**Operations: parked exception checks.** Each parked shipment is logged once at ERROR level ("parked after
N failed attempts", with tenant and shipment ids). To list them, and to re-queue one after fixing the cause:

```sql
SELECT tenant_id, shipment_id, shipment_ref, attempts, last_attempt_at, last_error
  FROM exception_checks WHERE due_at IS NULL AND attempts > 0 ORDER BY last_attempt_at;

UPDATE exception_checks SET due_at = now(), attempts = 0, generation = generation + 1
 WHERE tenant_id = '<tenant id>' AND shipment_id = '<shipment id>';
```

## Running the tests

### Backend

```powershell
.\mvnw.cmd test
```

Docker must be running: the integration tests start a throwaway PostgreSQL 17 container (Testcontainers)
and apply all Flyway migrations to it. They do not touch the Docker Compose database and need no `.env`.
The scheduler is disabled in tests; time is controlled with a mutable test clock.

Focused runs: `.\mvnw.cmd test "-Dtest=ShipmentStateMachinePropertyTest"`.

### Dashboard

```powershell
cd frontend
npm ci
npm run lint
npm run typecheck
npm test
npm run build
```

The tests run in jsdom against a mock API (MSW), so they need no backend, API key or `.env`. A request without
a mock handler fails the test.

### Continuous integration

[.github/workflows/ci.yml](.github/workflows/ci.yml) runs three jobs in parallel on every push and pull request,
on Ubuntu: the backend (`./mvnw -B -ntp verify` with Java 17), the dashboard (`npm ci`, lint, typecheck,
tests and build with the Node version from `frontend/.nvmrc`) and the deployment images (both images built,
`deploy/compose.yaml` started with throwaway passwords, then `deploy/ci/smoke-test.sh`, which also checks that
the backend works under the restricted database role). No job needs a secret.

## Limitations and trade-offs

- **Clock**: wall-clock UTC thresholds with no business-day calendar (weekend IN_TRANSIT gaps can raise
  STALLED). Exception lifecycle timestamps must not precede `opened_at`, so instance clocks must be
  synchronised.
- **Replay** is event-time only, not bitemporal ("as known at" a past moment is not supported), and reads the
  full event log of the shipment on each call (no snapshots or caching).
- **Projection rebuild**: changing the transition table, ranks or rules requires recomputing projections; a
  bulk recompute command does not exist yet (the reconciliation sweep re-evaluates exceptions).
- **Data retention**: idempotency records never expire; the event table blocks UPDATE/DELETE but not
  TRUNCATE by its owner (the deployment stack runs the application as a non-owner role without TRUNCATE).
- **Scale**: re-derivation reads a shipment's full event set on every ingestion that adds events, which suits
  tens to hundreds of events per shipment; the timeline is not paginated. Listings use OFFSET paging with
  an index for the default orders (V5); each list request also counts the matching rows, which grows with
  the tenant's size, and very deep pages and the non-default sort fields are not index-backed.
- **API**: no admin API for tenants (use the bootstrap profile); no
  rate limiting; refs containing `/` are only reachable via `?shipmentRef=`, and a shipment literally named
  `summary` has no detail route (use the list filter).
- **Dashboard**: the API key is held in the browser (memory and that tab's session storage), where any script
  running on the page could read it; a production deployment should keep keys on the server (a
  backend-for-frontend). The deployment stack ([docs/deployment.md](docs/deployment.md)) sets a strict Content
  Security Policy, which blocks inline and third-party scripts. Events that were not applied are marked from the
  shipment's ANOMALY exception records, so a marker appears only after the exception worker has evaluated the
  shipment (usually within seconds), and at most 100 such records per shipment are used.
- **Deliberately out of scope**: Spring Security, message brokers, caches and cloud services.

## License

See [LICENSE](LICENSE).
