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

- Step 4: idempotent, tenant-scoped event ingestion (`POST /v1/events`).
  - V2 migration: `shipments` (unique per tenant+ref, projection columns), `events`
    (composite FK (tenant_id, shipment_id, shipment_ref) -> shipments; natural key
    `UNIQUE NULLS NOT DISTINCT (tenant_id, shipment_id, event_type, occurred_at, location,
    payload_sha256)`; append-only triggers on UPDATE/DELETE), `idempotency_keys`
    (PK tenant_id+key, request hash, stored response). No DB defaults.
  - `CanonicalJson`: own Jackson 3 parser + hand-written canonical writer; independent of the
    HTTP JsonMapper. Sorted keys (UTF-16), arrays/nulls preserved, BigDecimal numbers written by
    numeric value (1 == 1.0 == 1e0 -> `1`), minimal string escaping, duplicate keys rejected.
    The stored payload is the canonical text; payload_sha256 is its SHA-256.
  - One transaction: claim key (INSERT ON CONFLICT DO NOTHING; a concurrent claimer waits,
    then replays or gets 409) -> shipments in sorted ref order (INSERT ON CONFLICT DO NOTHING
    + SELECT FOR UPDATE) -> events (ON CONFLICT ON CONSTRAINT uq_events_natural DO NOTHING)
    -> recompute projection of shipments with new events -> store response.
  - Tests: 108 total; ingestion over HTTP, 5 concurrency scenarios (stable over repeated runs),
    append-only + composite FK, mid-batch rollback (test-only trigger), canonical golden hash.

- Step 5: deterministic shipment state engine (full spec: `docs/design.md`).
  - The original Step 0 table was not in the repo; it was recovered by the owner and is now
    recorded verbatim in `docs/design.md` section 1 (authoritative) and in the test oracle
    `StepZeroTable`. CANCELLED is a reserved terminal state with no event.
  - Pure Java in `shipment.state`: `EventType` (12 types, pinned rank/tieBreak),
    `ShipmentState`, `TransitionTable` (Step 0 table), `ShipmentStateMachine.derive`,
    `EventTimestamp`, `EstimatedDelivery`. No Spring/JPA/HTTP/clock.
  - V3 migration: shipments.state (NOT NULL, CHECK), state_since, expected_delivery_at,
    ignored_event_count (NOT NULL, <= event_count). Precondition verified read-only: the
    compose DB was still at V1 (no shipments table).
  - Ingestion derives the projection in Java from all stored events under the shipment row
    lock (replaces the V2 SQL aggregate); payload hashes are re-verified on load.
  - Ingestion now rejects unsupported event types and invalid estimatedDeliveryAt (400).
  - Tests: 166 total; every table cell (240 checks) vs the literal oracle, 24 derivation
    scenarios, 8 seeded property tests (1000 seeds, differential vs a reference fold),
    projection integration (12), concurrency incl. stale-projection check (6). Mutation
    check: breaking one cell or the ETA freeze fails 8 tests.

- Step 6: read API (spec and examples: `docs/design.md` section 8). No migration, no dependency.
  - `GET /v1/shipments` (filters state, shipmentRef, created/updated ranges; page/size 20/100;
    whitelisted sort + unique `shipment_ref COLLATE "C"` tie-breaker; unknown params 400),
    `GET /v1/shipments/{ref}`, `GET /v1/shipments/{ref}/timeline` (fold order, verbatim
    canonical payload, hash re-verified), `GET /v1/shipments/summary` (one GROUP BY, all states).
  - Reads return the persisted projection; never re-derived. Other-tenant refs give the same 404.
  - `GET /v1/exceptions` was deferred here (no exception-record model existed yet); it was
    designed and implemented in Step 7.
  - Tests: 187 total; `ShipmentReadApiTest` (21). Mutation check: removing the tenant predicate
    from the read queries fails 14 of them.

- Step 7 (design approved; spec in design.md section 10). Phase 1 done: pure rule engine
  `exceptions.rules` (ExceptionRules, ExceptionThresholds, DetectionKeys, EventFingerprint
  LP-EVENT-FP/1, Candidate/Evaluation). STALLED/LATE/ANOMALY rules, historical set-once
  condition clearing, nextDueAt. Approved additive change: `ShipmentProjection.Anomaly` now
  carries its `RecordedEvent` (transition semantics unchanged). Tests: 220 total (+33 Phase 1,
  incl. invariant I11 "at most one anomaly per event"); mutation check fails 7 tests.

  Phase 2 done: `V4__exception_records.sql` (exception_records with tenant-safe shipment and
  actor FKs, episode key, one-active partial index, lifecycle/actor/time checks; exception_checks
  queue with generation, parking, watermark; `uq_api_keys_tenant_id`). Precondition verified
  read-only: compose DB still at V1, no api_keys rows. Schema only, nothing writes to it yet.
  Tests: 236 total (+16 `ExceptionSchemaTest`, Flyway test updated to V4).

  Phase 3 done: ingestion enqueue (same transaction, shipment_id order); `ExceptionWorker` (Tx A
  claim/evaluate/write/reschedule, Tx B generation-guarded retry bookkeeping, backoff, per-cycle
  exclusion, abort after 3 failures); `ExceptionReconciliation` sweep; scheduler (disabled in the
  `it` and `bootstrap` profiles); `ExceptionProperties`. Tests: 260 total (+24: 20 worker
  integration incl. overdue-row retry race with ingestion and resolution-style enqueue, blocked
  episode, historical clearing, terminal invalid-ETA reconciliation; 4 configuration). Mutation
  check: removing the generation guard fails 3 race tests.

  Phase 4 done: `GET /v1/exceptions` (status ACTIVE default / OPEN / ACKNOWLEDGED / RESOLVED / ALL,
  type, shipmentRef, paging, deterministic order), `GET /v1/exceptions/{id}`, `POST .../acknowledge`
  (idempotent; 409 if resolved), `POST .../resolve` (note required; 409 if resolved; enqueues the
  shipment first, same transaction). Tests: 273 total (+13 `ExceptionApiTest`, including the blocked
  episode released through the API); Step 6's "not implemented" test replaced by one asserting the
  route serves only persisted records. Mutation check: removing the tenant predicate fails 7 tests.

  Phase 5 done: `ExceptionConcurrencyTest` (6): 8 workers x 50 shipments, resolution vs worker (50,
  both orders), deterministic queue-row-before-record lock order, ack vs worker (50), one-active
  index race, ingestion + workers + resolutions + sweeps converging to a fresh evaluation. Stable
  over 3 extra concurrency runs and 3 full-suite runs. Lock-order mutation (record first) caught.
  Tests: 279 total. Step 7 complete.

- Step 8: historical state replay, `GET /v1/shipments/{ref}/state?asOf=` (design.md section 11).
  Pure `ShipmentStateMachine.deriveAsOf` (= derive over events with occurred_at <= asOf; inclusive;
  event-time semantics, so late-arriving events are included). Same read path as the timeline
  (tenant-scoped 404, payload hash verification); `asOf` validated with `EventTimestamp`; read-only.
  No migration or dependency. Tests: 298 total (+9 unit/property incl. differential vs the
  reference fold and terminal persistence over time, +10 PostgreSQL integration incl. read-only
  snapshot check). Mutation check: an exclusive boundary fails 7 tests.

- Step 9: CI and repository readiness. GitHub Actions workflow `.github/workflows/ci.yml`
  (push and pull request; Java 17 Temurin; Maven cache; `./mvnw -B -ntp verify`; Testcontainers on
  the runner's Docker; read-only permissions; surefire reports uploaded on failure). README rewritten
  (overview, features, architecture with Mermaid diagram, setup, API examples, replay, exceptions,
  limitations). design.md and progress.md reviewed against the implementation.

- Final engineering audit follow-ups. C1: `POST /v1/events` reads the body with a hard 1 MiB cap
  (413 for a declared oversized `Content-Length` without reading it; chunked bodies stop at the cap
  + 1 byte); README corrected (JUnit 6; idempotent replay is semantically, not byte-for-byte,
  identical). Tests: 304 total.

- Step 10: exception worker retry policy (audit C3, design.md section 13). Failures are classified
  as infrastructure (no claim, connection/resource/transaction errors, SQLState classes 08/53/57/58,
  a failed Tx B) or row-specific (everything else after a claim). Row-specific failures no longer
  abort the cycle; they back off and park the row (`due_at` NULL, `attempts > 0`) at
  `worker.max-attempts` (default 5). Infrastructure failures charge no attempt, defer the row by
  2 minutes and still abort after 3 in a row. New events reset the budget; a resolution gives one
  more attempt; the sweep leaves rows with `attempts > 0` alone. `last_error` and logs keep only the
  class, SQLState and first message line. No migration or dependency (new test-only repeatable
  script `R__test_controlled_worker_failure`). Tests: 320 total (+12 retry-policy integration,
  +3 classification, +1 property; the former "aborts after three consecutive failures" test now
  asserts that row failures do not abort). Mutation checks (old abort rule, never parking, no
  sweep guard, no infrastructure classification) each caught.

- Step 11: worker draining and reconciliation eligibility (audit C2 + C4, design.md section 14).
  C2: `ExceptionWorker.drain` repeats batches until nothing is due, a batch aborts on infrastructure
  failures, `worker.max-run-duration` (default 50 s, monotonic clock) elapses, or shutdown is requested
  (checked before every claim, never inside a transaction); the scheduler calls it with an in-instance
  overlap guard and a stop flag set on `ContextClosedEvent`; `worker.fixed-delay` default 60 s -> 10 s;
  `spring.task.scheduling.shutdown.await-termination=true` (30 s). C4: the sweep enqueues a row only if
  it is missing, or (attempts = 0, not already due, and) its event watermark or rules version is stale,
  or its stored due_at is later than `ExceptionRules.nextDueAt` recomputes under the configured
  thresholds (extracted from `evaluate`, one formula); healthy rows get no write at all. Sweep writes
  are conditional on the generation read (`enqueueForReconciliation`), so concurrent ingestion, workers
  and resolutions win. No migration or dependency. Tests: 340 total (+9 drain, +9 reconciliation,
  +1 differential property over 1000 seeds with random thresholds, +1 property). Two existing sweep
  tests changed on purpose (a healthy non-terminal row is no longer re-enqueued; keyset batching now
  uses a rules-version bump). Mutation checks (single-batch drain, no budget, old condition (d), (d)
  never flags, no generation CAS, no already-due filter) each caught.

- Step 12: listing indexes (audit C5, design.md section 15). `V5__listing_indexes.sql`:
  `ix_shipments_tenant_created (tenant_id, created_at)`, `ix_exception_records_tenant_opened
  (tenant_id, opened_at)` and the partial `ix_exception_records_active_opened` (OPEN/ACKNOWLEDGED).
  Measured on a throwaway PostgreSQL 17 with synthetic data (1M shipments per tenant): default listings
  from ~117 ms (full scan + sort, deep pages spilling to disk) to < 1 ms for early pages; no API change.
  Cursor pagination, optional counts and sort indexes on mutable columns documented, not implemented.
  The repositories expose their listing SQL package-privately so tests EXPLAIN the real statements.
  Tests: 347 total (+3 shipment and +3 exception index-usage tests, +1 migration test); removing each
  index fails its test.

- Phase 2 (frontend dashboard), F1: `frontend/` scaffold (see `frontend/README.md`). React 19,
  TypeScript 6, Vite 8, Tailwind CSS 4, React Router 7, TanStack Query 5, Recharts 3, Lucide; Vitest +
  Testing Library; ESLint with `no-console` as an error. Exact pins, each at least two weeks old;
  React Router 7 and TypeScript 6 chosen for Node 22.14 and typescript-eslint compatibility. Vite proxies
  `/v1` and `/actuator/health` to the backend (no CORS on the backend, so same origin is required).
  `.npmrc` `legacy-peer-deps=true` works around an npm 10 crash on a Vitest optional peer; all required
  peers checked. No backend change. Planned next: F2 API client and connection page, F3 app shell,
  F4-F8 pages, F9 optional key management, F10 polish and CI.

- F2: API layer and API configuration page. `api/client.ts` (fetch wrapper: key only in X-API-Key,
  typed query strings that drop empty values, problem JSON -> `ApiError`, 401 on the stored key ->
  disconnect and clear the cache), `api/types.ts` (all endpoints, matching the Java records), key store
  (memory + sessionStorage, never localStorage; UI sees only the key prefix), TanStack Query defaults
  (retry once only on network/5xx). Connection page: backend health, key validated against
  `/v1/tenant` before it is stored, tenant details, disconnect, "rejected key" notice. 26 tests (MSW
  mock API; unexpected requests fail the test). End-to-end check against the real backend (throwaway
  PostgreSQL 17, jar run with `-Duser.timezone=UTC`) through the Vite proxy: health, tenant, 401 problem
  JSON, list and summary shapes, strict 400; the key never appeared in backend or Vite logs.

- F3: application shell and routing (React Router 7, `app/routes.tsx`). Navy sidebar on large screens,
  top bar with a modal navigation drawer below 1024 px (Escape, backdrop or navigating closes it; focus
  moves in and back), skip link, active-page marking, tenant name and key prefix in the sidebar.
  `RequireApiKey` sends unconnected visitors to API configuration and back afterwards (path and query
  only). Shared components: status badges (every shipment state, exception type and status, each with a
  text label), Badge, PageHeader, loading, empty and error states (404 without retry), document titles,
  not-found page. Overview, shipments, exceptions and analytics are placeholders naming their endpoints
  until F4-F8. Tests: 37 (routing, guard and return, drawer, badges, states). Mutation check: disabling
  the guard fails a test.

- F4: shipments list (`/shipments`, GET /v1/shipments). Filters (state applies immediately; exact
  reference and created/updated ranges apply with "Apply"; local time sent as UTC; a range whose start is
  after its end is blocked before sending, like the backend), sortable headers for the six whitelisted
  fields (aria-sort), pagination with page size, previous page kept on screen while the next loads. All
  state lives in the page URL (1-based page) and is parsed into typed values, so invalid or unknown URL
  values are dropped instead of triggering the API's strict 400. Empty tenant, no match (clear filters),
  page past the end (go to last page) and error (retry) states; fewer columns on small screens. Tests: 51
  (+14: search model and page, asserting exact query strings). Mutation check: forwarding an invalid
  state fails two tests. End-to-end: six frontend-shaped queries (filters, sorts, paging, millisecond
  `createdFrom`, `%2C` in `sort`) all accepted by the real backend through the Vite proxy.

- F5: shipment details (`/shipments/:ref`). Header (state badge and since), facts, and tabs kept in the URL:
  timeline (processing order, location, received time, payload as plain-text JSON on demand), time travel
  (GET .../state?asOf=: presets for first/last event or a local time sent as UTC; `asOf` in the URL so a
  view can be shared; state then vs now, events applied and after) and the shipment's exceptions of every
  status. Back link restores the list's filters. Refs with `/` and the ref `summary` are loaded through the
  exact-ref list filter (the backend returns 400 for `/v1/shipments/A%2FB`, verified end-to-end); timeline
  and time travel are shown as unavailable for refs with `/`. Accessible tabs (arrow keys). Tests: 64 (+13).
  Mutation check: requesting the timeline for a `/` ref fails two tests. End-to-end against the real backend:
  detail, timeline (payload object), time travel with millisecond `Z` and `+05:30` instants, the `/` and
  `summary` lookups and the exceptions filter all behave as the frontend expects.

- F6: exception management (`/exceptions`). Status tabs (Active default, Open, Acknowledged, Resolved,
  All), type filter and exact shipment filter, paging, all in the URL and sanitised like the shipments list;
  a one-line reason per record from its type-specific details. Records open in a drawer at
  `/exceptions/:id` over the same list (Escape or close returns to the filtered list): lifecycle with the
  acting key prefixes, condition-cleared hint (records are never auto-resolved), labelled detection details
  plus raw JSON. Acknowledge (OPEN only) and Resolve (note required, 1-1000 non-blank characters, sent
  trimmed); the updated record shows at once and every exception list refreshes; a 409 shows the backend's
  message and reloads the record. "View" links carry an explicit aria-label (screen-reader names otherwise
  lost the space before visually hidden text). Tests: 76 (+12). Mutation check: dropping the blank-note
  check fails a test. End-to-end against the real backend: the worker opened an ANOMALY record; list,
  detail, acknowledge (twice), blank-note 400, resolve, repeated resolve 409 and acknowledge-after-resolve
  409 all behave as the UI expects.
- F7: overview dashboard (`/overview`). Headline tiles (shipments, in progress = non-terminal states, out for
  delivery, needs attention = exception + delivery failed, active exceptions with the unacknowledged count),
  each leading to its filtered list where one exists. Shipments by state as a one-hue bar list in lifecycle
  order with figures and shares (no donut; colour validated, figures printed so the list is its own text
  equivalent); active exceptions by type; latest five active exceptions and five most recently updated
  shipments. Every figure comes from existing endpoints (`/v1/shipments/summary`; counts are list requests
  with size=1). Refreshes every minute and on demand; an empty tenant gets empty states, not empty charts.
  Failure handling uses TanStack Query's own state, no copy of the data: a request that never loaded
  (`isLoadingError`) shows its error in its card with "Retry section" (accessible name "Retry section:
  <card>", retries that request only), and tiles fed by it read "Not available right now"; the active and
  unacknowledged counts, which have no card, are named in a page notice instead. A request that loaded before
  and then fails to refresh (`isRefetchError`) keeps its last data on screen, its tiles carry a small "Stale"
  marker, and the notice lists those sections with the time of their data (grouped by time; "everything
  shown is from ..." when all are stale), gives one reason and "Refresh all figures" (all eight requests).
  The notice is a labelled region; screen readers hear only its headline, through a polite role="status"
  region that is always mounted and changes only when the kind of problem changes, not on each further
  failure. The header shows the oldest data time on the page, so stale figures never look freshly updated.
  The Refresh button shows only manual refreshes: busy (disabled, spinner, aria-busy) until all eight
  refetches settle, no overlapping rounds; the automatic one-minute refresh runs silently. The interval
  test drives the real timer (only setInterval faked, public APIs only) instead of reading
  `query.observers`.
  Visual review at 1440 px and 375 px against a seeded backend (plus an empty tenant and a stopped backend)
  found and fixed: bar tracks of unequal length per row (now one shared grid via subgrid), zero rows below
  4.5:1 contrast, exception summaries and long references cut off, a wrapping "All shipments" link, five
  stacked tiles filling the first phone screen (now two columns), and a Stale marker that wrapped tile labels
  on phones (now beside the figure). With the real timer and a stopped backend: data stays, the announcement
  changed once while all eight requests failed, all five tiles were marked Stale, Refresh never looked busy;
  on a first-load failure tiles were unavailable, not stale. Also fixed a race in a routing test (the
  shipments request could land after cleanup and fail the next test; about 1 in 7 full runs).
  Tests: 89 (+13). Mutation checks, each failing a test: counting terminal instead of non-terminal states;
  errors taking precedence over retained data; the spinner following automatic refreshes; hiding the
  isolated count failures; no Stale marker on summary tiles; an announcement that changes with each stale
  section; a card retry that refreshes everything; a 30 s or 90 s interval. End-to-end against the real
  backend with four seeded shipments and an ANOMALY record: the summary, all six exception counts and both
  recent lists return what the page expects; the summary without a key is 401; the key never appears in logs.
- F8: analytics (`/analytics`, `?range=7d|30d|90d`, default 30d; 90 days in weekly buckets counted back from
  today, the oldest one shorter). Tiles: shipments created, delivered, delivered on time, median time to delivery,
  exceptions opened, shipments with ignored events. Sections: shipments created per period (column chart);
  where this period's shipments are now (bar list, each state linking to the exact filtered list); deliveries
  per period with time to delivery (median, 90th percentile, histogram; from the earliest event of any type,
  firstOccurredAt, which is event time, not createdAt, and not pickup-to-delivery, labelled as such) and delivery
  against the ETA (strict: the backend grace is not exposed); exceptions opened per period by type (stacked
  columns; Stalled #2a78d6, Late #eb6834, Anomaly #199e70, each at least 3:1 on white with every pair
  distinguishable under colour-vision deficiencies; legend with totals) with handling times for that cohort; the ten in-progress shipments longest in
  their current state. Counts are size=1 list requests; deliveries and exceptions are newest-first scans that
  stop at the window start, capped at 2,000 records with a visible "partial" note. A shared limiter keeps at
  most six requests in flight. Charts use Recharts (already a dependency) on a lazily loaded route, so the main
  bundle is unchanged (441 kB; the analytics chunk is 384 kB, 111 kB gzipped); every chart has a hover tooltip
  and a "View as table" switch, and the drawing is hidden from assistive technology. Each section has its own
  loading, empty, error ("Retry section"), stale and partial states; refresh is manual only. The placeholder
  page is removed. Review fixes: the metric first called "transit time" is named "time to delivery" with its
  exact definition (a test pins it to firstOccurredAt, not createdAt), and the Anomaly colour moved from #1baf7a
  (2.82:1 on white) to #199e70 (3.41:1; a test pins all three). Tests: 115 (+26, including real Recharts
  rendering with a ResizeObserver stub). Mutation
  checks, each failing a test: scans not stopping at the window start, a delivery exactly on its ETA counted as
  late, overlapping buckets, seven concurrent requests. End-to-end against the real backend with seeded data:
  every tile matched an independent calculation from the raw API (41 created, 15 delivered, 15 of 15 on time,
  12 h median time to delivery, 11 exceptions), the 90-day range returned 13 weekly buckets, no request failed, and the
  key never appeared in logs. Browser review at 1440 px and 375 px: no page overflow; on phones the "Longest in
  current state" table drops its date column to fit, and the handling table scrolls inside its card.
- F9: API-key management (`/settings/api-keys`, sidebar link "API keys"), on the existing `/v1/api-keys`
  endpoints with no backend change. Lists the tenant's keys (label, prefix, Active/Revoked, created, revoked) with
  Active, Revoked and All tabs, and marks the key this browser uses ("This browser", matched by prefix). Create: label
  checked like the backend (1-100 non-blank characters, sent trimmed); the secret is shown once in a dialog (hidden
  by default, Show, Copy with a clipboard-manager warning) that cannot close until "I have stored this key
  securely" is ticked; the secret stays in that dialog's state only (mutation `gcTime: 0` plus `reset()`; never in
  the query cache, a URL, storage or a log); "Use this key in this browser" switches the connection. Revoke:
  confirmation naming the label and prefix; the last active key cannot be revoked (the backend allows it and the
  tenant could never get a key again); revoking this browser's own key warns first, then disconnects on purpose
  with a new reason shown on the connection page. New `Dialog` component (focus moves in, Tab stays inside,
  Escape, focus returns; can be non-dismissible). Tests: 133 (+18). Mutation checks, each failing a test: the
  last active key revocable, the secret kept in the mutation cache, the one-time dialog dismissible before
  confirming, the own key revoked without disconnecting, the label sent untrimmed. End-to-end against the real
  backend: the single key's Revoke was blocked; a key created in the UI came back with `Cache-Control: no-store`,
  switching to it worked, revoking the old key made it answer 401 while the new one worked, revoking the
  browser's own key disconnected with the explanation, and no full key appeared in any log. Browser review found
  and fixed: a label error shown before typing (it appeared on blur, which development-mode double effects
  trigger; validation now runs on submit), and a phone layout where the key table overflowed and a visually
  hidden header widened the page (the prefix now sits under the label on phones; the scroll box is positioned).
  Also made the F8 concurrency test robust: it released requests at the first arrival, so under full-suite load
  it sometimes peaked at five and failed (about 1 in 7 runs); it now waits for the full burst of six and checks no
  seventh starts. Six full runs in a row then passed; it still fails if the limit is raised to seven.
- F10: polish, accessibility and the frontend CI job. CI: a second job in `.github/workflows/ci.yml`, in parallel
  with the backend job ("Frontend (lint, typecheck, test, build)": `actions/setup-node@v7` with the Node version
  from `frontend/.nvmrc` and the npm cache, then `npm ci`, lint, typecheck, tests, build; same triggers, read-only
  permissions); the workflow comment now says Flyway applies V1-V5. A dry run of those steps in a `node:22` Linux
  container (Node 22.23.5) passed, including `npm ci` from the lockfile written on Windows. F9 review follow-ups:
  revoking now fetches the key list again and re-checks the last-key and own-key rules before sending, so a stale
  page cannot revoke the last active key (verified end to end: with the other key revoked behind the page's back,
  the revoke was refused and no DELETE was sent); dialogs render at the end of <body> and make the app `inert`
  while open; the blocked Revoke button is `aria-disabled` and focusable, so its explanation is announced. Polish:
  every animation and transition is `motion-safe:`; a route error page replaces React Router's developer screen
  and explains a lazily loaded page whose code is gone after a deploy (verified on a production build with the
  Analytics chunk deleted); the chart hover band is lighter so every series keeps 3:1 contrast while hovered; the
  time-to-delivery note is pinned by a test. Tests: 138 (+5). Mutation checks, each failing a test: no fresh
  re-check before revoking, the page not made inert, the blocked button still opening the dialog (this first
  passed: the test's Enter closed the dialog again, so the test now checks after each action), spinners animating
  regardless of reduced motion, chunk errors not recognised.

## Phase 2 summary
- The dashboard (F1-F10) covers every read and action of the public API: connection and key handling, overview,
  shipments with details, timeline and time travel, exception management, analytics and API-key management.
- Same origin only (the backend has no CORS); the API key travels only in the X-API-Key header and lives in memory
  and this tab's session storage.
- CI checks the backend and the frontend on every push and pull request.
- Open follow-ups: optionally server-side key handling (a backend-for-frontend) for production. (The
  last-active-key rule is now enforced by the backend, see below.)

## Backend: last-active-key protection
- `DELETE /v1/api-keys/{id}` refuses to revoke a tenant's last active key with 409 problem+json ("This is the
  tenant's last active API key. Create another key before revoking it."); the key keeps working. Other responses
  are unchanged: 204 (revoked, or already revoked), 404 (unknown or another tenant's id, also when it is that
  tenant's last key), 401. Revoking the calling key is still allowed while another key is active. No migration,
  no dependency change, no frontend change (the F9/F10 page already shows a 409's detail).
- Concurrency: a count followed by an update is not safe under READ COMMITTED (two revocations of different keys
  each see two active keys and update different rows). `ApiKeyService.revoke` therefore first locks the tenant's
  row (`FOR NO KEY UPDATE`), then loads the key, returns at once if it is already revoked, counts active keys and
  refuses at one. `FOR NO KEY UPDATE` was chosen over `FOR UPDATE` because foreign-key checks take
  `FOR KEY SHARE`, so issuing keys and ingesting events for the tenant never wait for a revocation.
- Tests: +14 (four existing tests now issue a spare key before revoking). `ApiKeyConcurrentRevocationTest`
  forces the dangerous interleaving (another transaction holds the lock and has revoked key A, uncommitted;
  revoking B waits on the lock, seen in `pg_stat_activity`, then refuses), revokes every key of a tenant at once
  (20 rounds, exactly one survives), revokes one key from five threads (all 204, the other key stays), revokes
  while issuing (never zero keys), and checks the lock does not block issuing. Mutation checks, each failing a
  test: no tenant lock, no count, counting revoked keys, `FOR UPDATE` instead of `FOR NO KEY UPDATE`, the
  already-revoked check moved after the count.

## Frontend fix: navigation without a connected key
- Symptom: without a key, every sidebar link (Overview, Shipments, Exceptions, Analytics, API keys) and every direct
  address seemed to stay on API configuration. Cause: `RequireApiKey` (F1) answered every protected page with
  `<Navigate to="/settings/connection" replace>`, so the page flashed past with no explanation, and API keys sat under
  the same guard. Routes and links were correct; the dev server serves the checked-out branch, so the earlier
  "Page not found" on `/settings/api-keys` came from a branch before F9.
- Fix (frontend only): the guard now renders a connection prompt in place of the page (`ConnectionRequired`): the
  address, the active sidebar item, the tab title and a reload all stay on the page, nothing is requested, and
  "Go to API configuration" returns to the same page and filters after connecting. A key rejected by the API (401)
  now shows the prompt in place with the existing "rejected" message. Each protected route names its page in a
  route `handle`. The API-keys prompt also shows the bootstrap command for a tenant's first key (managing keys
  through the API needs an active key, so the page cannot create the first one). Revoking this browser's own key
  still goes to API configuration with its explanation, now by an explicit navigation. Authentication is unchanged.
- Tests: 157 (+19): every sidebar link and every protected address (direct and reloaded) without and with a key, `/`,
  404, the first-key help, connecting from the prompt, a 401 in place. Mutation checks, each failing tests: the old
  redirect back, no guard at all (pages then send unhandled API requests), no first-key help, no navigation after
  revoking the own key. Browser check: without a key against the running dev app (all six links, direct addresses,
  phone width without page overflow); with a key against a throwaway backend and database (all pages, reloads,
  filters kept, 404).
- Follow-up in the same PR: the first CI runs failed on timing, not on the fix. Three assertions waited only for the
  router's location and then read the page, but React Router updates its location before React draws the new route,
  so slower runners still showed the old page. They now wait for the new page's heading (tests only); locally the
  suite then passed 15 runs in a row and 6 runs under parallel load, where it had failed 2 of 8 before.

## Frontend fixes: UI review (PR #8)
- Context: Acme, the first tenant of the local development database, was seeded through `POST /v1/events` with 10
  shipments and 30 events covering seven of the ten states (delivered, in transit, out for delivery, delivery
  failed, exception, returned, label created) and 4 exceptions (2 STALLED, 1 LATE, 1 ANOMALY). A local script did this
  (hidden key prompt, localhost only, one fixed Idempotency-Key, replay verified); it is not in the repository. A
  read-only walkthrough of every page against that data found two gaps, and its review found a third.
- Analytics: "Longest in current state" said "The 10 in-progress shipments" while 7 were listed (it printed the list
  limit as a count). It now reads "The in-progress shipments (up to 10) ...".
- Shipment timeline: the header said "4 (1 ignored)" but nothing showed which event was not applied. The timeline
  API has no per-event flag, so the timeline now also loads the shipment's ANOMALY exception records (read-only) and
  marks each event they name with a badge ("Not applied: After terminal") and an amber dot. Cleared conditions are
  skipped, resolved records still count, `INVALID_ESTIMATED_DELIVERY` (event still applied) has its own label, and
  a failed load keeps the full timeline with a note. Limits: markers appear after the worker has run, and at most
  100 records per shipment are used (see frontend/README.md).
- Shipment Refresh: it reloaded the header, timeline and time travel but not the exception lists, so a new anomaly
  could show without its marker until that list went stale. Refresh now also reloads this shipment's exception
  lists, and no other shipment's.
- Tests: 163 (+6). Mutation checks, each failing a test: the old wording, cleared records kept, every anomaly treated
  as ignored, markers not passed, the error note removed, the old Refresh, a Refresh that reloads every exception
  list. Browser check (read-only, Acme data): ACME-1007 marks only its scan after delivery, ACME-1001 has no marker,
  the analytics text sits above the 7 rows, Refresh re-requests the anomaly list, no overflow at 375 px, no console
  errors. CI on main after the merge (run #28): backend 361 tests, frontend 163 tests, lint, typecheck and build.

## Demo data script
- `scripts/seed-demo-data.ps1` (written for Windows PowerShell 5.1 and PowerShell 7; tested on 5.1) recreates the
  dataset used for the PR #8
  review on any existing tenant: 10 shipments and 30 events, the same scenarios, with event times relative to the
  start of the current UTC hour instead of fixed dates, and references `DEMO-1001` ... `DEMO-1010` (configurable with
  `-RefPrefix`). It replaces the one-off local script, which was tied to the Acme tenant and to one day.
- Safety: the key is read with a hidden prompt (or passed as a SecureString), shown only by prefix and never stored;
  only localhost backends are accepted; nothing is sent until the user types `yes` (or, for automation, passes the
  exact tenant name); if any demo reference already exists for the tenant, nothing is sent; one stable
  Idempotency-Key per prefix (an identical batch is replayed, a different one refused with 409); no deletes, resets or
  tenant creation. `-DryRun` shows the plan with no key and no request. Exit codes: 0 seeded and verified, 1 failed,
  2 nothing sent.
- Verification by the script itself: the ingestion counts, every shipment's state, state-since time, ETA, first and
  last event and event counts, and the 4 expected exceptions (waiting up to 60 s for the worker).
- Tested against a throwaway backend and database only (two throwaway tenants), never the development database:
  non-localhost URL refused before any prompt, backend down, malformed key, unknown key (401), wrong confirmation (0
  rows), first run (10 shipments, 30 events, 4 exceptions), rerun refused with nothing sent, the same references in a
  second tenant, and a second set with another prefix; the script's own checks printed 63 PASS and 0 FAIL, and no key
  appeared in its output or the backend logs. Not automated: the two interactive prompts, because Windows PowerShell
  reads them from the console and not from redirected input (the hidden-key prompt is the same call as in the original
  script, which worked; the "type yes" prompt is a plain `Read-Host`). Only Windows PowerShell 5.1 was tested
  (PowerShell 7 was not installed). A bug found by these tests was fixed first: `-ConfirmTenantName` was ignored
  inside the script's main function.

## Deployment packaging
- Backend image (`Dockerfile`): multi-stage Maven build (BuildKit cache for `~/.m2`, tests skipped: CI runs them),
  Spring Boot layered extraction, Temurin 17 JRE pinned by digest, uid 10001, JVM in UTC (the jar does not set it;
  only the Maven plugins did), health check on `/actuator/health`. The build context is an allow-list.
- Web image (`deploy/web.Dockerfile`): the dashboard built with Node 22, served by Caddy 2 (pinned by digest, uid
  10002) with `deploy/Caddyfile`: same origin for `/v1` and exactly `/actuator/health` (other actuator paths 404),
  SPA fallback, year-long caching for hashed assets, a strict CSP with nothing inline (the built bundle needs
  none), the usual security headers, HSTS and `upgrade-insecure-requests` only over HTTPS, 1 MiB body limit, no
  access log (it would record X-API-Key), no admin API, no source maps.
- Full stack (`deploy/compose.yaml`, project `logipulse-stack`, separate from the dev database): only the web server
  is published, on 127.0.0.1:8088 by default. Backend and web: read-only root file system, all capabilities
  dropped (web keeps NET_BIND_SERVICE, which Caddy's binary needs to start), no-new-privileges, capped logs.
- Database roles: `logipulse_owner` (owns the schema, runs Flyway via `SPRING_FLYWAY_USER`) and `logipulse_app`
  (SELECT/INSERT/UPDATE; no UPDATE on events, no access to the Flyway history), created by
  `deploy/postgres/init/10-roles.sh`; the grants are applied by a mounted Flyway `afterMigrate` callback after every
  migration, so no migration or application code changed. SCRAM passwords for every TCP connection (the image
  trusts loopback by default), CONNECT revoked on `postgres` and `template1`. Production settings are environment
  variables only (no new properties file).
- Tested on throwaway containers only (never the development database): backend image 12 runtime checks; web
  image 33 proxy checks plus a browser walk-through of every page with no CSP violation; stack 33 checks (roles,
  per-table privileges, denied DELETE/TRUNCATE/DDL/temp tables, password rejection, non-root, read-only file
  systems, bootstrap with `compose run`) and 9 write-path checks as the app role (worker, acknowledge, resolve, key
  create/revoke, last-key 409); the demo script passed through both proxies. Not tested: HTTPS with a real domain,
  several backend replicas.
- Documented in `docs/deployment.md`.
- CI (deployment images): a third job builds both images, starts the stack with throwaway passwords and runs
  `deploy/ci/smoke-test.sh` (19 checks: web server routing and CSP, 401/200, bootstrap, event ingestion, key
  create/revoke and last-key 409, refused DELETE/TRUNCATE/DDL/events UPDATE and the exact per-table privileges of
  `logipulse_app`, no permission errors in the backend log). Uses only `actions/checkout` and the runner's Docker;
  no secrets, no image push, no build cache (still about 1 minute on GitHub's runners). Verified locally on a
  throwaway stack, including that it fails when the app role gets an extra privilege or the web server is down; the
  first GitHub runs passed all 19 checks.

## Next
Recommended order (from the read-only review after PR #8; the README and frontend/README were then updated to
describe the whole product, and the demo-data script and the deployment packaging followed):
1. Done: deployment packaging, with a CI job that builds and smoke-tests the images (see above).
2. Operational hardening: idempotency-record expiry, metrics and request IDs, rate limiting at the proxy.
3. Contract and end-to-end tests: an API contract (OpenAPI or contract tests) to catch drift between the hand-written
   frontend types and the backend; a small browser smoke test and automated accessibility checks in CI.
4. Domain features: bulk projection recompute command, per-tenant thresholds, business-day calendar, timeline
   pagination, server-side key handling (a backend-for-frontend).

## Decisions
- Package-by-feature; pure-Java state machine with no Spring dependencies.
- API keys: random 32 bytes, SHA-256 hash stored, no Spring Security (no new dependency).
- All ids/timestamps from the app and the injected Clock; no DB now()/defaults.
- Fold order: (occurred_at, rank, type ordinal, location nulls first, canonical payload).
  Never received_at or id. Same order for expected_delivery_at.
- First event for an unknown shipment_ref creates it: INSERT ... ON CONFLICT DO NOTHING,
  then SELECT ... FOR UPDATE.
- Test isolation: fresh tenant per test in one shared PostgreSQL container; no data is wiped.
  Cross-tenant processes (exception worker, reconciliation sweep) are isolated by parking other
  tenants' queue rows (never deleting them) or by the package-private tenant-scoped sweep seam.
- Replay asOf filters on occurred_at, under /v1. Tenants/keys via bootstrap-profile runner.
- No auto-resolve of exceptions. jqwik to be tried later; seeded JUnit tests until then.
- Done in V2: payload_sha256 is part of the events natural key.
- JSON in Hibernate goes through `persistence.Jackson3JsonFormatMapper` (Spring Boot's
  Jackson 3 JsonMapper). Hibernate 7.2 only ships a Jackson 2 mapper and would silently use
  the Jackson 2 databind that flyway-core pulls in; a test asserts the Jackson 3 mapper.
  JdbcClient stays the fallback if Hibernate json mapping ever proves unreliable.
- jsonb values: use typed records (BigDecimal) for exact numbers; untyped Map reads
  decimals back as Double.
- Resolved: event payloads/hashes never go through the HTTP JsonMapper or Hibernate's JSON
  mapper. The controller takes raw bytes; `CanonicalJson` parses and writes the canonical
  text itself; repositories insert it with `cast(:payload as jsonb)`. Changing spring.jackson.*
  cannot change a hash. (Hibernate JSON mapping stays for other jsonb attributes.)
- Event write path uses explicit SQL (JdbcClient in the JPA transaction): ON CONFLICT and
  FOR UPDATE semantics must be exact. Timestamps bound as OffsetDateTime UTC (`SqlTime`).
- Lock order for ingestion: idempotency key, then shipments sorted by ref, then the changed
  shipments' exception_checks rows sorted by shipment_id. Every writer of several queue rows uses
  (tenant_id, shipment_id) order; resolution locks the queue row before the exception record; the
  exception worker never waits (SKIP LOCKED). Keep these orders in any future writer.
- Superseded in Step 5: event_type must be one of the 12 supported types (400 otherwise); the
  DB keeps only the V2 format check so new types need no migration. Fold order "type ordinal"
  is the explicit `EventType.tieBreak`, never `Enum.ordinal()`.
- MANDATORY (R6): every event writer acquires the shipment row lock before inserting events,
  then derives and writes the projection under that lock. No other code writes projections.
- ETA (expected_delivery_at) is frozen immediately before the first terminal transition; the
  terminal-entering event and any later event (incl. same-terminal) never change it.
- Shipment state changes never resolve exception records (no auto-resolve).
- Changing ranks/tie-breaks or the transition table re-derives history: treat as a versioned
  change and recompute projections. No bulk recompute command exists yet (Step 8's replay is a
  read-only, per-request derivation); raise ExceptionRules.RULES_VERSION when exception rules change.
- occurredAt: ISO-8601 with offset, max microsecond precision (timestamptz), 1970..9999.
  Different spellings of the same instant are semantic duplicates, but make a different
  request hash (idempotency compares the canonical request body).
- Absent/null payload == `{}`; absent/null location == NULL. Unknown request fields -> 400.
- Idempotency records have no expiry yet; events TRUNCATE is not blocked (owner-only op).
- Test-only schema lives in `db/testmigration` as repeatable (R__) scripts, loaded only by
  the `it` profile, so it never takes a production version number.
- Tenant isolation convention (applies to every feature): services take
  `UUID tenantId` as an explicit first argument taken from `TenantContext`, never from request
  input; repositories expose only tenant-scoped queries (no unscoped findById/findAll).
  The only cross-tenant statements are `ApiKeyRepository.findByHash` (to authenticate) and the
  system processes' work discovery: the exception worker's queue claim and the reconciliation
  sweep. Everything after a claim uses the claimed tenant id explicitly.
  Cross-tenant ids return 404, not 403. New tenant-owned tables carry `tenant_id` and their
  lookups/unique keys include it.
- Repositories are small EntityManager classes, not Spring Data interfaces: app-assigned ids
  persist without merge's extra SELECT, and no global finders are exposed by default.
- TenantContext is thread-bound; async work must receive the tenant id as an argument.
