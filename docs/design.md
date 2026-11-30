# LogiPulse design: shipment state engine

Source of truth for shipment state derivation. Section 1 is the **original Step 0 table**
(authoritative; preserve exactly). Everything after it is a Step 5 implementation decision,
approved separately. Code: `com.deekshith.logipulse.shipment.state` (pure Java: no Spring, JPA, HTTP,
clock or I/O). The test `StepZeroTable` holds a verbatim copy of section 1 and checks every cell.

## 1. Original Step 0 transition table (authoritative)

`stays` = state unchanged · `→ S` = transition to S · `X` = invalid · `*` / `resume` = conditional

| Current state | ETA_UPDATED | LABEL_CREATED | PICKED_UP | Movement | OUT_FOR_DELIVERY | DELIVERY_ATTEMPTED | EXCEPTION | RETURN_INITIATED | DELIVERED | RETURNED |
|---|---|---|---|---|---|---|---|---|---|---|
| PENDING | stays | → LABEL_CREATED | → IN_TRANSIT | → IN_TRANSIT | → OUT_FOR_DELIVERY | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
| LABEL_CREATED | stays | stays | → IN_TRANSIT | → IN_TRANSIT | → OUT_FOR_DELIVERY | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
| IN_TRANSIT | stays | X | stays | stays | → OUT_FOR_DELIVERY | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
| OUT_FOR_DELIVERY | stays | X | X | → IN_TRANSIT | stays | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
| DELIVERY_FAILED | stays | X | X | → IN_TRANSIT | → OUT_FOR_DELIVERY | stays | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
| EXCEPTION | stays | X | → resume | → resume | → OUT_FOR_DELIVERY* | → DELIVERY_FAILED* | stays | → RETURNING | → DELIVERED* | → RETURNED |
| RETURNING | stays | X | X | stays | stays | stays | → EXCEPTION | stays | X (DELIVERED_DURING_RETURN) | → RETURNED |
| DELIVERED / RETURNED / CANCELLED | X | X | X | X | X | X | X | X | stays if DELIVERED, else X | stays if RETURNED, else X |

- Movement = `ARRIVED_AT_FACILITY`, `DEPARTED_FACILITY`, `IN_TRANSIT` (identical behaviour).
- `resume` = `IN_TRANSIT`, or `RETURNING` if `returnInitiated`.
- EXCEPTION row with `returnInitiated`: `OUT_FOR_DELIVERY*` → RETURNING; `DELIVERY_FAILED*` → RETURNING;
  `DELIVERED*` → X.
- Terminal states: DELIVERED, RETURNED, CANCELLED. No incoming event changes a terminal state; the
  same terminal event leaves its matching terminal state unchanged; other events are invalid.
- CANCELLED is a terminal **state** only. There is no CANCELLED event.

## 2. Approved interpretations

| # | Rule |
|---|---|
| B1 | Initial state is PENDING. |
| B2 | `returnInitiated` becomes true when a RETURN_INITIATED event is **applied**; it never resets. |
| B3 | DELIVERED in EXCEPTION with `returnInitiated` is classified as `DELIVERED_DURING_RETURN`. |
| B4 | A `stays` cell is applied (valid, state unchanged). An `X` cell is not applied. |
| B5 | X events stay in the immutable log, are skipped for state, and are reported as anomalies. Validity is decided only during derivation, never at ingestion (it depends on fold position). |
| B6 | Leaving the EXCEPTION state never resolves an exception record (no automatic exception resolution). |
| CANCELLED | Reserved terminal state (option a): in the enum and the DB check, handled as terminal, never derived. No CANCELLED event or operator command. |
| R6 | **Mandatory:** every event writer must acquire the shipment row lock (`SELECT ... FOR UPDATE`) before inserting events for that shipment. |

## 3. Deterministic order (progress.md decision)

Sort key, ascending: `(occurred_at, rank, tieBreak, location nulls first, canonical payload text)`,
plus the raw type name as a final key that only separates distinct **unknown** stored types (for
known types `rank` + `tieBreak` already identify the type). Strings compare with `String.compareTo`
(UTF-16 code units). Sorting happens in Java, never in SQL (collation and `jsonb::text` formatting
must not matter). Never `received_at`, insertion order or event id. Events with an equal key are the
same fact (the key equals the natural duplicate key) and are counted once.

On load every payload is re-canonicalized and checked against `payload_sha256`; a mismatch raises
`StoredEventIntegrityException` and rolls back the transaction.

### Ranks and tie-breaks (implementation decision, pinned by tests)

| tieBreak | Event | Rank |
|---|---|---|
| 0 | ETA_UPDATED | 5 |
| 1 | LABEL_CREATED | 10 |
| 2 | PICKED_UP | 20 |
| 3 / 4 / 5 | ARRIVED_AT_FACILITY / DEPARTED_FACILITY / IN_TRANSIT | 30 |
| 6 | OUT_FOR_DELIVERY | 40 |
| 7 | DELIVERY_ATTEMPTED | 50 |
| 8 | EXCEPTION | 60 |
| 9 | DELIVERED | 70 |
| 10 | RETURN_INITIATED | 80 |
| 11 | RETURNED | 90 |
| — | unknown stored type | 1000, tieBreak `Integer.MAX_VALUE`, then raw type name |

Rank only matters at an identical `occurred_at` (microseconds). DELIVERED (70) is applied before
RETURN_INITIATED (80), so at a tie the physical delivery wins. Explicit constants, never
`Enum.ordinal()`. Changing a value is a deliberate, versioned change followed by recomputing projections.

## 4. Derivation

Fold over the sorted, de-duplicated events from PENDING:

- **Unknown type:** not applied; anomaly `UNKNOWN_EVENT_TYPE`; counted as ignored.
- **X cell:** not applied; anomaly `INVALID_TRANSITION`, `AFTER_TERMINAL` (terminal row) or
  `DELIVERED_DURING_RETURN`; counted as ignored.
- **Applied (`→ S` or `stays`):** `state_since` moves to the event's `occurred_at` **only if the state
  changes**; RETURN_INITIATED sets `returnInitiated`.

Derived values:

| Value | Definition |
|---|---|
| `state` | Final state of the fold. Never CANCELLED. RETURNING implies `returnInitiated`. |
| `state_since` | `occurred_at` of the last event that changed the state; null iff PENDING. |
| `first_occurred_at` / `last_occurred_at` | Min / max `occurred_at` over **all** events, including ignored and unknown ones. |
| `event_count` | Number of distinct events. |
| `ignored_event_count` | Events not applied (X cells, unknown types). Always `<= event_count`. |
| `expected_delivery_at` | See section 5. |

## 5. expectedDeliveryAt

- Contract field: top-level payload key `estimatedDeliveryAt`.
- Format: ISO-8601 timestamp **with offset**, at most microsecond precision, years 1970-9999,
  normalized to UTC (`EventTimestamp`, the same rule as `occurredAt`). Date-only values are rejected.
- Ingestion: validated on **every** event type; an invalid value returns 400 and rejects the whole batch.
- An event may change the ETA only if it is **applied and the state before and after it is
  non-terminal**. So the ETA is **frozen at its value immediately before the first terminal
  transition**: neither the event entering the terminal state nor any later event (including a
  repeated same-terminal `stays`, and including an explicit null) changes it.
- Eligible event: valid timestamp → set; explicit `null` → clear; absent → unchanged.
- Invalid value in stored (legacy) data: ETA unchanged, anomaly `INVALID_ESTIMATED_DELIVERY`; the event
  is still applied to the state and does **not** count toward `ignored_event_count`.

## 6. Unknown event types

- Ingestion rejects any `eventType` outside the 12 supported types with 400 (listing them).
- No DB check on the type list (V2's format check stays): adding a type needs no migration.
- Stored unknown types never break derivation (section 4).

## 7. Persistence (V3) and transaction flow

V3 adds to `shipments`: `state varchar(20) NOT NULL` (CHECK: the 10 states, CANCELLED reserved),
`state_since timestamptz` (CHECK `(state = 'PENDING') = (state_since IS NULL)`),
`expected_delivery_at timestamptz`, `ignored_event_count integer NOT NULL`
(CHECK `0 <= ignored_event_count <= event_count`). No defaults: V3 fails loudly on a non-empty table.

In the ingestion transaction (lock order: idempotency key, then shipments sorted by ref, then, since
Step 7, the changed shipments' `exception_checks` rows sorted by shipment_id), after the
batch's events are inserted and while each changed shipment's row lock is still held: load all of
its events, derive, write every projection column (`updated_at` from the injected Clock). Concurrent
writers queue on the row lock; under READ COMMITTED each statement sees the previous writer's committed
events, so the projection can never be stale. All-duplicate batches skip the recompute (unchanged set).

## 8. Read API (Step 6)

All routes are under `/v1/*`, so the API-key filter applies (`X-API-Key`; missing, unknown or revoked
keys get the identical 401). The tenant always comes from `TenantContext`; no route accepts a tenant id.
Every SQL statement has `tenant_id = :tenantId`, including the pagination count. Reads return the
**persisted projection**; nothing is re-derived on read. A shipment of another tenant returns exactly
the same 404 as a ref that does not exist. Errors are `application/problem+json`.

### `GET /v1/shipments`

| Parameter | Meaning |
|---|---|
| `state` | Exact shipment state (`PENDING` ... `CANCELLED`). |
| `shipmentRef` | Exact, case-sensitive ref. |
| `createdFrom` / `createdTo`, `updatedFrom` / `updatedTo` | ISO-8601 with offset; half-open `[from, to)`; `from > to` is 400. |
| `sort` | `field` or `field,asc|desc`; fields `createdAt` (default `createdAt,desc`), `updatedAt`, `stateSince`, `lastOccurredAt`, `expectedDeliveryAt`, `shipmentRef`. |
| `page` / `size` | 0-based page (default 0); size 1-100 (default 20). A page past the end is 200 with empty `content`. |

Ordering is always completed by `shipment_ref COLLATE "C" asc` (unique per tenant, byte order
independent of database locale), so pages never overlap or skip rows. Nullable sort fields sort
`NULLS LAST` in both directions. Unknown or repeated parameters (including `tenantId`) are 400, so a
typo never silently widens a result.

```json
{"content":[{"shipmentId":"…","shipmentRef":"S-002","state":"DELIVERED","stateSince":"2026-09-02T07:00:00Z",
  "expectedDeliveryAt":"2026-09-02T18:00:00Z","firstOccurredAt":"2026-09-02T06:00:00Z",
  "lastOccurredAt":"2026-09-02T07:00:00Z","eventCount":2,"ignoredEventCount":0,
  "createdAt":"2026-09-02T08:00:00Z","updatedAt":"2026-09-02T08:00:00Z"}],
 "page":0,"size":20,"totalElements":1,"totalPages":1,"sort":"createdAt,desc"}
```

### `GET /v1/shipments/{shipmentRef}`

One shipment (same fields as a `content` item). No query parameters. 404 `Shipment not found.` for
unknown and other-tenant refs alike.

### `GET /v1/shipments/{shipmentRef}/timeline`

The shipment's immutable events in the fold order of section 3 (sorted in Java with
`RecordedEvent.FOLD_ORDER`; `received_at` and the id are returned but never used for ordering).
`payload` is the stored canonical JSON emitted verbatim, so it hashes to `payloadSha256`; payloads are
re-verified on read and a mismatch fails the request (`StoredEventIntegrityException`).

```json
{"shipmentId":"…","shipmentRef":"TL","eventCount":2,"events":[
  {"eventId":"…","eventType":"PICKED_UP","occurredAt":"2026-09-05T08:00:00Z","location":null,
   "payload":{"a":[2,1],"n":1.5,"z":1},"payloadSha256":"…","receivedAt":"2026-09-06T01:00:00Z"},
  {"eventId":"…","eventType":"DELIVERED","occurredAt":"2026-09-05T12:00:00Z","location":null,
   "payload":{},"payloadSha256":"…","receivedAt":"2026-09-06T00:00:00Z"}]}
```

### `GET /v1/shipments/summary`

One grouped query (`GROUP BY state`) in PostgreSQL; every state is present, 0 if none.

```json
{"totalShipments":5,"byState":{"PENDING":1,"LABEL_CREATED":1,"IN_TRANSIT":1,"OUT_FOR_DELIVERY":0,
  "DELIVERY_FAILED":0,"EXCEPTION":0,"RETURNING":0,"DELIVERED":2,"RETURNED":0,"CANCELLED":0},
 "withExpectedDelivery":2,"withIgnoredEvents":1}
```

### Routing notes

- The literal `/v1/shipments/summary` wins over `/{shipmentRef}`. A shipment whose ref is literally
  `summary` is reachable via `?shipmentRef=summary` and `/v1/shipments/summary/timeline`.
- Refs containing `/` cannot be a path segment (servlet containers reject encoded slashes); use
  `?shipmentRef=`. Other characters work URL-encoded.

### Query strategy

Listing: one `count(*)` plus one page query, both with the same tenant-scoped WHERE (skipped page query
when empty or past the end). Detail: one query. Timeline: two queries (shipment, its events). Summary:
one grouped query. No N+1. SQL is built only from constant fragments; all inputs are bound. No new
index: the unique `(tenant_id, shipment_ref)` index serves ref lookups and the existing
`(tenant_id, shipment_id, occurred_at)` index serves timelines. A `(tenant_id, state, created_at)` index
(in a future migration) is the first candidate once per-tenant shipment counts make filtered listings slow.

### `GET /v1/exceptions`: implemented in Step 7 (see section 10)

The note below is the Step 6 record of why the route was deferred; the proposed design was approved,
refined and implemented in Step 7.

#### Step 6 note: not implemented (missing dependency)

There is no exception-record model: no table, no worker. Shipment anomaly counts and the `EXCEPTION`
state are not exception records, so serving them under this route would be misleading. The route
returns 404. Proposed minimal design for the exception-worker step (needs approval):

- Table `exception_records` (V4): `id`, `tenant_id`, `shipment_id` + `shipment_ref` (composite FK like
  events), `rule` (e.g. `SHIPMENT_IN_EXCEPTION`, `ETA_PASSED`, `INVALID_EVENT`), `detection_key`
  (deterministic, e.g. the triggering event's natural key), `status` (`OPEN`/`RESOLVED`), `opened_at`,
  `resolved_at`, `resolved_by`; unique `(tenant_id, shipment_id, rule, detection_key)` so the worker is
  idempotent; no DB defaults (Clock).
- Worker evaluates rules from the persisted projection and the derived anomalies; it only opens
  records. Resolution is explicit (no auto-resolve, per progress.md).
- Then `GET /v1/exceptions?status=OPEN` with the same tenant scoping and pagination as listings.

## 10. Exception management (Step 7, approved design)

Implementation status: **Phase 1 done** (pure rule engine, `com.deekshith.logipulse.exceptions.rules`);
**Phase 2 done** (`V4__exception_records.sql`); **Phase 3 done** (worker, queue writes, scheduling,
reconciliation); **Phase 4 done** (lifecycle API); **Phase 5 done** (concurrency verification). Step 7 is
complete.

### Concurrency verification (Phase 5)
`ExceptionConcurrencyTest`, real parallel transactions on PostgreSQL 17; any thread exception (including
deadlocks) fails the test, and forced interleavings use held locks instead of timing:
- 8 workers × 50 due shipments, 3 rounds: each shipment evaluated exactly once, 100 records, no failures.
- Resolution racing the worker, 50 shipments in both orders: no deadlock; every blocked episode E2 opened
  exactly once after its E1 was resolved.
- Deterministic lock order: with the queue row held, a resolution waits **without** holding the record
  (verified with `FOR UPDATE NOWAIT`). Swapping the resolve order (record first) fails this test.
- Acknowledgement racing condition-cleared marking, 50 times: both changes applied, all checks hold.
- Two concurrent inserts of different STALLED episodes: the second waits on the uncommitted index entry,
  then does nothing; exactly one active record.
- Ingestion + 3 workers + resolutions + sweeps together: no failures; generations only increase; a fresh
  evaluation of every shipment finds nothing left to open and no unmarked ended condition; at most one
  active STALLED/LATE per shipment.

Test isolation note: the reconciliation sweep is global by design. In the shared test database other test
classes leave deliberately broken shipments (failure-trigger refs, tampered payload hashes), so the mixed
concurrency test uses a package-private tenant-scoped `sweep(rulesVersion, onlyTenant)` seam, and worker
tests park other tenants' rows after a global sweep. Production always sweeps every tenant.

### Exception API (Phase 4)

All routes are under `/v1/*` (API-key filter; identical 401 for missing, unknown or revoked keys). The
tenant and the actor (the calling API key) come from `TenantContext`; another tenant's record returns
exactly the same 404 as an unknown id. Errors are `application/problem+json`.

| Route | Behaviour |
|---|---|
| `GET /v1/exceptions` | `status` = `ACTIVE` (default: OPEN + ACKNOWLEDGED), `OPEN`, `ACKNOWLEDGED`, `RESOLVED` or `ALL`; `type` (STALLED, LATE, ANOMALY); `shipmentRef` (exact); `page` / `size` (20, max 100). Order: `opened_at desc, shipment_ref, exception_type, detection_key` (byte order, unique). Unknown or repeated parameters (incl. `tenantId`) → 400. |
| `GET /v1/exceptions/{id}` | One record. No query parameters. |
| `POST /v1/exceptions/{id}/acknowledge` | OPEN → ACKNOWLEDGED (time, actor). Already ACKNOWLEDGED → 200 unchanged. RESOLVED → 409. |
| `POST /v1/exceptions/{id}/resolve` | Body `{"resolutionNote": "..."}` (stripped, 1-1000 chars, else 400). OPEN / ACKNOWLEDGED → RESOLVED (time, actor, note). RESOLVED → 409; the original note is never overwritten. |

Resolve runs in one transaction: it first enqueues the shipment (`ExceptionCheckQueue.enqueue`: due now,
generation +1, attempts unchanged), which locks the queue row before the record (approved lock order),
then updates the record conditionally (`WHERE status IN ('OPEN','ACKNOWLEDGED')`). A failed resolve rolls
back its enqueue. Acknowledge touches only the record and does not enqueue.

```json
{"id":"…","shipmentId":"…","shipmentRef":"S-A","type":"LATE","detectionKey":"ETA=2026-10-01T12:00:00.000000Z",
 "status":"RESOLVED","details":{"state":"OUT_FOR_DELIVERY","expectedDeliveryAt":"2026-10-01T12:00:00.000000Z","grace":"PT1H"},
 "openedAt":"…","acknowledgedAt":"…","acknowledgedBy":{"keyId":"…","keyPrefix":"lp_1a2b3c4d"},
 "resolvedAt":"…","resolvedBy":{"keyId":"…","keyPrefix":"lp_1a2b3c4d"},"resolutionNote":"carrier confirmed new ETA",
 "conditionClearedAt":null}
```

Actors are shown by key id and non-secret prefix (tenant-scoped join) and remain shown after the key is
revoked; a revoked key cannot act. Lifecycle timestamps must not precede `opened_at` (DB check): with clock
skew between instances, a resolve on an instance whose clock is behind the worker's would be rejected
(known limitation; NTP-synchronised clocks are assumed).

### Phase 3 as implemented
- **Ingestion** (`EventIngestionService`): inside its transaction, after the projections, enqueues every
  shipment with new events via `ExceptionCheckQueue.enqueueAfterIngestion` (due now, attempts 0,
  generation +1), in shipment_id order. Duplicate-only batches enqueue nothing.
- **Worker** (`ExceptionWorker.runOnce`): one shipment per `REQUIRES_NEW` transaction (Tx A): claim
  `FOR UPDATE SKIP LOCKED`, `ShipmentRepository.tryShareLock` (`FOR SHARE SKIP LOCKED`; locked → skipped,
  stays due), read the event log via `EventLogReader` (hashes verified), evaluate, open INSERT candidates
  with `ON CONFLICT DO NOTHING`, set `condition_cleared_at` once, then reschedule/park with the watermark
  (success also resets attempts and last_error). On failure Tx A is rolled back and Tx B
  (`recordFailure`) writes attempts / last_attempt_at / last_error / backoff `min(2^attempt min, 60 min)`
  only if the generation is unchanged. Each shipment is tried once per cycle. A mismatch between the
  persisted event_count and the event log is logged as a warning (rules use the event log, so the result
  is still correct). *Superseded in Step 10:* the original "abort after 3 consecutive failures of any kind"
  and the unbounded hourly retries were replaced by the retry policy in section 13.
- **Reconciliation** (`ExceptionReconciliation.sweep`): the section-7 conditions (a)-(d), keyset batches
  of `reconciliation.batch-size` over `(tenant_id, id)`, one queue write per row. Since Step 10
  it leaves rows in failure handling (`attempts > 0`) alone (section 13); since Step 11 it enqueues only
  missing or stale rows, with generation-conditional writes (section 14).
- **Scheduling** (`ExceptionSchedulingConfiguration`): `@Scheduled(fixedDelay)` worker, cron sweep in UTC,
  sweep on `ApplicationReadyEvent`; disabled when `logipulse.exceptions.worker.enabled=false` (the `it`
  test profile and the one-shot `bootstrap` profile, whose process must exit after the runner). Since
  Step 11 each worker invocation drains several batches within a time budget (section 14).
- **Configuration** (`ExceptionProperties`, `logipulse.exceptions.*`): threshold overrides merged onto the
  approved defaults and validated at startup.

V4 as implemented matches the approved schema, plus three small additive checks in the same style:
`ck_exception_detection_key_not_blank`, `ck_exception_details_is_object` (details must be a JSON object)
and `evaluated_rules_version >= 1` inside `ck_exception_checks_watermark`. It also adds
`uq_api_keys_tenant_id UNIQUE (tenant_id, id)` on api_keys (new constraint in V4; V1 not edited), the
target of the tenant-safe actor foreign keys. Referenced API keys cannot be deleted (NO ACTION); they are
only ever revoked, so historical actors stay valid.

### Principles
The worker only **opens** records; status changes only through explicit API calls (no auto-resolve).
Rules are a pure function `ExceptionRules.evaluate(events, activeRecords, now, thresholds)`; `now`
comes from the injected Clock. State, frontier and ETA come from `ShipmentStateMachine.derive` (the
same function ingestion used for the projection). Events and the projection are only read.

### Types, conditions and episode identities (`detection_key`)

| Type | Condition holds | Detection key |
|---|---|---|
| STALLED | state non-terminal and `now - T >= threshold(state)`; T = frontier instant = max occurred_at over all events (incl. ignored/unknown) | `T=<T>` |
| LATE | state non-terminal and not RETURNING, ETA set, `now >= ETA + grace` | `ETA=<ETA>` |
| ANOMALY | the event has an anomaly in `derive(S)` (any of the five kinds) | `EVENT=<event id>` |

Instants in keys: UTC, exactly six fractional digits (`2026-09-01T10:00:00.000000Z`).

- **STALLED episode = T.** Equal-timestamp events and late-arriving older events never start a new
  episode, even if they change the derived state; any strictly newer event does (state change,
  "stays" scan, ignored or unknown event). State is not part of the identity.
- **One ANOMALY record per stored event for its lifetime.** A classification change (e.g.
  INVALID_TRANSITION → AFTER_TERMINAL) creates no new record; the original `details` are kept; the
  record stays active. A derivation reports at most one anomaly per event (Step 5 invariant I11).
- Progress point P = the last event in fold order at T; its id and fingerprint go into STALLED
  `details` for traceability only.

### Fingerprint `LP-EVENT-FP/1`
`lowercase hex(SHA-256(encode))`, `encode = ascii("LP-EVENT-FP/1") || field(event_type) ||
field(occurred_at) || field(location) || field(payload_sha256)`, with `field(null) = 0x00` and
`field(bytes) = 0x01 || uint32 big-endian length || bytes`. Length prefixes make delimiters harmless;
null differs from empty; `payload_sha256` is the stored hash of the canonical payload.

### Thresholds (configurable; approved defaults)
STALLED: PENDING 72h, LABEL_CREATED 72h, IN_TRANSIT 48h, OUT_FOR_DELIVERY 12h, DELIVERY_FAILED 48h,
EXCEPTION 24h, RETURNING 120h (all non-terminal states required, positive). LATE grace 60 minutes
(>= 0). Wall-clock UTC, no business-day calendar.

### Condition ended (`condition_cleared_at`, historical, set once)

| Type | Ended when |
|---|---|
| STALLED (T_r) | frontier advanced beyond T_r, or the state is terminal |
| LATE (ETA_r) | state terminal or RETURNING, or the ETA is no longer ETA_r |
| ANOMALY (event) | the event no longer has **any** anomaly (a changed kind does not end it) |

Set once, never cleared or updated; never changes status, details or detection key. If a late older
event later makes the state non-terminal again, the timestamp stays set and the original STALLED/LATE
episode is never reopened (its key exists); a new STALLED episode needs fresh progress (new T), a new
LATE episode a new ETA.

### Scheduling (`nextDueAt`)
Earliest of the STALLED deadline (T + threshold, if non-terminal) and the LATE deadline (ETA + grace,
if in scope) that is strictly after now; overdue conditions contribute nothing; none → park the queue
row. Every way a new record can become insertable re-enqueues: new events (ingestion), a future
deadline (kept due_at), resolving a blocking record (resolution, same transaction), threshold/rules
changes and missed enqueues (reconciliation sweep with the event-count + `RULES_VERSION` watermark).

### Approved persistence and concurrency design (Phases 2-4)
V4 adds `exception_records` (composite tenant FKs to shipments and api_keys actors; episode unique key;
partial unique index allowing one active STALLED/LATE per shipment; lifecycle/actor/time CHECKs) and
`exception_checks` (one row per shipment, never deleted; `due_at` NULL = parked; monotonically
increasing `generation` bumped by every write; evaluation watermark). Worker: one shipment per
transaction, `FOR UPDATE SKIP LOCKED` on the queue row and `FOR SHARE SKIP LOCKED` on the shipment;
retry bookkeeping in a separate transaction only if the generation is unchanged. Resolution locks the
queue row before the record and enqueues in the same transaction. Multi-row queue writers lock in
`(tenant_id, shipment_id)` order.

## 11. Historical state replay (Step 8)

`GET /v1/shipments/{shipmentRef}/state?asOf=<timestamp>` re-derives the shipment's projection from the
immutable event log as of an instant. No migration, no new dependency, read-only.

- **Derivation**: `ShipmentStateMachine.deriveAsOf(events, asOf)` = `derive({e : occurred_at <= asOf})`:
  the Step 5 state machine itself (fold order, transition table, return handling, terminal rules, ETA
  freeze). The boundary is **inclusive**, to the microsecond; events with equal `occurred_at` are included
  together and folded in the agreed order.
- **Event-time semantics** (progress.md decision "replay asOf filters on occurred_at"): an event received
  later but occurring by `asOf` is included. Replay answers "what was the state at asOf, given everything
  known now", not "what did we believe at asOf" (no received_at filter; that would be a bitemporal query).
  Consequently a late-arriving event can change the replayed history of earlier instants.
- **Before the first event**: 200 with `state: PENDING`, `eventCount: 0`, null timestamps.
- **At or after the last event**: equal to the persisted projection (tested).
- **Integrity and isolation**: the same read path as the timeline: tenant-scoped shipment lookup (another
  tenant's ref gives the identical 404) and every stored payload re-canonicalized and checked against
  `payload_sha256`, including events after `asOf` (a mismatch fails the request with
  `StoredEventIntegrityException`).
- **Validation**: `asOf` is required, exactly once, and the only parameter (others, including `tenantId`, →
  400). Same rule as event times (`EventTimestamp`): ISO-8601 with offset, at most microsecond precision,
  1970-9999; a `+` offset must be URL-encoded as `%2B` (an unencoded `+` decodes to a space → 400).
- **Read-only**: a read-only transaction that writes nothing; tests verify shipments, events, exception
  records and the exception queue are unchanged after replays.

```json
{"shipmentId":"…","shipmentRef":"R-1","asOf":"2026-09-01T13:00:00Z","state":"OUT_FOR_DELIVERY",
 "stateSince":"2026-09-01T12:00:00Z","expectedDeliveryAt":"2026-09-01T15:00:00Z",
 "firstOccurredAt":"2026-09-01T08:00:00Z","lastOccurredAt":"2026-09-01T12:00:00Z",
 "eventCount":3,"ignoredEventCount":0,"totalEventCount":5,"eventsAfterAsOf":2}
```

`eventCount` / `ignoredEventCount` / `firstOccurredAt` / `lastOccurredAt` refer to the replayed events
(occurred by `asOf`); `totalEventCount` counts all stored events and `eventsAfterAsOf` the excluded ones.
Cost: one shipment lookup plus one read of the shipment's events per call (no caching or snapshots).

## 12. Verified properties (seeded tests, 1000 seeds)

| # | Property |
|---|---|
| — | `derive` equals an independent reference fold over the literal Step 0 table |
| I1 | Permutation invariance |
| I2 | Duplicate invariance |
| I3 | Adding an event that sorts after all others = exactly one more step |
| I4 | Events sorting after the first terminal transition change neither state, `state_since` nor ETA |
| I5 | Events sorting before it may change the outcome (e.g. RETURN_INITIATED before DELIVERED); only re-derivation is asserted |
| I6 | Stored projection = `derive(all stored events)` after concurrent ingestion (integration tests) |
| I7 | Same time/type/location with different payloads stay distinct, in stable order |
| I8-I10 | Never CANCELLED; RETURNING ⇒ `returnInitiated`; `ignored <= count`; `state_since` null iff PENDING |

## 13. Exception worker retry policy (Step 10)

Fixes audit finding C3: every failure counted toward "abort the cycle after 3 consecutive failures",
claims are ordered by `due_at`, retries were unbounded (hourly forever) and the reconciliation sweep pulled
backed-off rows forward to now. A block of about 180 or more contiguous, persistently failing rows could
therefore keep the head of the queue and starve every healthy shipment behind it. No migration: the policy
uses the existing `attempts`, `due_at`, `last_error` and `last_attempt_at` columns.

### Failure classification (`ExceptionWorker.classify`)
| Kind | What | Examples |
|---|---|---|
| Infrastructure | no claim (connection or claim failure); a `TransactionException`, `TransientDataAccessException`, `RecoverableDataAccessException` or `DataAccessResourceFailureException`; a JDBC transient, recoverable or connection exception; an SQLState of class 08, 53, 57 or 58 anywhere in the cause chain; a failed Tx B | pool exhausted, connection reset, admin shutdown, too many connections, failed commit |
| Row-specific | anything else that fails after a successful claim | `StoredEventIntegrityException`, constraint violations, rule or serialization errors, trigger errors (`P0001`) |

A misclassified infrastructure failure usually also fails Tx B, which then counts as infrastructure.

### Policy
- **Row-specific failure**: Tx B charges an attempt (`attempts + 1`, `last_error`, `last_attempt_at`) and
  reschedules with `min(2^attempt min, 60 min)`, or, when `attempts + 1 >= worker.max-attempts`
  (default 5: retries after 2, 4, 8 and 16 minutes, about 30 minutes in total), **parks** the row
  (`due_at` NULL) and logs one ERROR line. The cycle continues with other rows and the infrastructure
  counter is reset (Tx B worked, so the database is healthy).
- **Infrastructure failure**: no attempt is charged, so an outage never parks healthy shipments. If there is
  a claim, Tx B only defers the row to `greatest(due_at, now + 2 min)` with `last_error`, so even a
  misclassified row cannot stay at the head of the queue. The cycle aborts after 3 consecutive
  infrastructure failures (a success or a recorded row failure resets the count).
- Every bookkeeping write still requires the generation captured at claim time; a newer request from
  ingestion, a resolution, the sweep or another worker wins (also over parking).
- A successful evaluation is unchanged and resets `attempts` to 0 and `last_error` to NULL.
- `last_error` and the log lines contain the exception class, the SQLState and the first line of the
  most specific message (for database errors the server's primary message: no SQL text and no
  `Detail:` lines, which can quote row values). Stack traces are logged at DEBUG only. Never payloads or keys.

### Parked rows
- Identification: `due_at IS NULL AND attempts > 0`. This is unambiguous because a successful evaluation
  always sets `attempts = 0`, so a row parked after a successful evaluation (no next deadline) has `attempts = 0`.
- Recovery:
  - **new events**: due now, `attempts = 0`, a fresh budget (new data may fix the problem);
  - **a resolution**: due now, attempts kept, so one more attempt; parked again if it fails;
  - **manual re-queue** by an operator after fixing the cause:
    `UPDATE exception_checks SET due_at = now(), attempts = 0, generation = generation + 1 WHERE tenant_id = ? AND shipment_id = ?`.
- **Reconciliation** (daily and at startup) never touches a row with `attempts > 0`, neither parked nor
  backing off: the guard is in the candidate query and in the sweep's UPDATE (race-safe). Missing rows
  are still inserted. This prevents a retry storm of every broken shipment at each startup and 03:00 run.

### Verification
`ExceptionRetryPolicyTest` (12, PostgreSQL 17; failures injected per shipment ref and SQLState through
the test-only `test_worker_failures` table and a trigger on the completion write) covers:
- one failing row and 150 failing rows (more than a batch) ahead of healthy rows;
- parking at the threshold, and no automatic retries afterwards;
- recovery through a new event, and one more attempt through a resolution;
- the generation guard during the final attempt, and stale park or defer writes;
- infrastructure aborts without charging attempts;
- the success reset;
- 4 concurrent workers charging each failing row exactly once;
- the sweep leaving parked and backing-off rows alone.

`ExceptionFailureClassificationTest` (3) covers classification and message sanitising. Mutation checks
(the old abort rule, never parking, no sweep guard, every failure treated as row-specific) are each caught.

### Known limitations
- A bad deploy that makes every evaluation fail parks rows within about 30 minutes. It is noisy (one ERROR
  line per parked row) and recoverable (new events or the manual re-queue), but not automatic.
- A row that fails persistently with an infrastructure-classified error is deferred every 2 minutes and
  never parked. This is not reachable today: no statement or lock timeout is configured and the worker
  never waits on locks.
- At Step 10 the worker still drained one batch per cycle (audit C2) and the sweep still re-enqueued every
  healthy non-terminal shipment (C4); both were resolved in Step 11 (section 14).

## 14. Worker draining and reconciliation eligibility (Step 11)

Fixes audit findings C2 and C4. No migration and no dependency; the exception rules, the lifecycle, the
Step 10 retry policy and the generation guard are unchanged.

### C2: one invocation drains several batches
Root cause: `runOnce()` claimed at most `batch-size` rows and the scheduler then waited `fixed-delay`
(60 s) even with more work due, so throughput was capped at about 100 rows per minute per instance.

- `ExceptionWorker.drain(stopRequested)` repeats batches. A batch is the former `runOnce()` cycle, which
  is still available, with the same per-row transactions and per-batch "tried" set, so the `NOT IN` list
  stays at most `batch-size` long. It returns when:
  - a batch found nothing more due (`NO_WORK`);
  - a batch aborted after 3 consecutive infrastructure failures (`ABORTED`; the next attempt is at the next
    invocation);
  - `worker.max-run-duration` elapsed (`BUDGET`, default 50 s);
  - a stop was requested or the thread was interrupted (`STOPPED`).
- The budget and stop conditions are checked before every claim, never inside a transaction: the row in
  progress always commits or rolls back normally. The budget uses a monotonic clock (`System.nanoTime`),
  not the application clock.
- Row-specific failures do not end a drain. A block of failing rows is handled in one invocation, and
  parked and backing-off rows are not due, so they are not claimed.
- One shipment and one connection at a time, so a drain cannot exhaust the pool or use more than one core.
  Concurrent drains (other instances) are separated by SKIP LOCKED as before.
- Scheduler (`ExceptionScheduler`):
  - `fixedDelay` (default changed from 60 s to **10 s**) never overlaps an invocation with itself, and an
    in-instance guard refuses a concurrent invocation, for example with a larger scheduler pool.
  - On `ContextClosedEvent`, which is published before lifecycle beans stop and before the connection pool
    is destroyed, a stop flag makes the running drain, and the sweep between batches, return after the
    current row or batch.
  - `spring.task.scheduling.shutdown.await-termination=true` (period 30 s) lets that finish.
- Under a sustained backlog the worker is busy about 50 s of every 60 s, and idle pickup latency is at most
  about 10 s.

### C4: reconciliation enqueues only missing or stale rows
Root cause: condition (d) selected every non-terminal shipment, because STALLED and LATE thresholds are
configurable and the queue does not record which thresholds a row was scheduled with. Every startup and
every 03:00 run therefore re-evaluated all active shipments ahead of fresh ingestion.

The fix rests on the scheduling rule being pure. `ExceptionRules.nextDueAt(state, frontier, eta, asOf,
thresholds)` is extracted from `evaluate()`, which now calls it. For a healthy row the persisted projection
(`state`, `last_occurred_at`, `expected_delivery_at`) equals the derivation the rules used, and `evaluated_at`
is the evaluation's `now`. So the stored `due_at` can be recomputed exactly.

A shipment is enqueued only if:
- (a) it has no queue row; or its row has `attempts = 0` and is not already due (`due_at` NULL or in the
  future), and
- (b) its event watermark is stale (`evaluated_event_count` NULL or below `event_count`), or
- (c) it was evaluated with an older `RULES_VERSION`, or
- (d) it is non-terminal and `nextDueAt(..., asOf = evaluated_at, configured thresholds)` is earlier than
  `due_at` (NULL means never). In other words, the row was scheduled with thresholds that are no longer
  configured:
  - shortened: re-enqueued, because the condition may already hold;
  - lengthened: a row parked by its schedule gets a deadline ahead and is evaluated once;
  - unchanged: never selected.

Anomalies on terminal shipments are still found through (b). Rows already due are skipped, because they
need nothing and a generation bump could only supersede a worker's failure bookkeeping. Parked and
backing-off rows stay protected (Step 10).

Writes: `ExceptionCheckQueue.enqueueForReconciliation` inserts a missing row with `ON CONFLICT DO NOTHING`,
or makes an existing row due now only if its generation still equals the one the sweep read (and
`attempts = 0`, `FOR UPDATE SKIP LOCKED`). A concurrent ingestion, worker evaluation or resolution
therefore always wins, and the sweep never pulls a just-evaluated row back to now.

Queries: the claim query and its partial index are unchanged. The sweep remains one keyset pass over
`shipments` joined to its queue row; (d) is computed in Java per non-terminal row. No new index. The scan
cost is unchanged; writes and worker evaluations for healthy rows drop to zero.

### Verification
- `ExceptionDrainTest` (9, with a fake monotonic ticker and no sleeps):
  - 250 rows drained in 3 batches in one invocation;
  - an immediate return when nothing is due;
  - an exact stop at the time budget;
  - 4 concurrent drains evaluating each row once;
  - infrastructure aborts, and row failures that do not stop the drain;
  - a stop request taking effect after the row in progress;
  - an interrupted thread;
  - the scheduler's overlap guard and context-close stop.
- `ExceptionReconciliationTest` (9):
  - healthy rows are never written: non-terminal, with an ETA, parked by schedule, and terminal;
  - an already-due row is untouched;
  - a missing row is recreated;
  - a stale watermark, including on a terminal shipment, is reconciled;
  - a rules-version bump is reconciled;
  - shortened STALLED threshold, shortened LATE grace, and lengthened threshold;
  - ingestion between the sweep's read and write wins.
- `ExceptionRulesPropertyTest`: `nextDueAt` equals `evaluate()`'s schedule and an independent restatement of
  the rule over 1000 seeds with random thresholds.
- Mutation checks, each caught:
  - single-batch drain;
  - no budget;
  - old condition (d);
  - (d) never flags;
  - no generation compare-and-set;
  - no already-due filter.

### Remaining risks
- (d) relies on the persisted projection matching the event log (rule R6). A writer that changed events
  without updating `event_count` would be missed by both (b) and (d), as before.
- The sweep still reads every shipment at startup and daily. That is fine at the current scale; it could
  later be narrowed by an index.
- Fresh ingestion still waits behind an older backlog (claims are ordered by `due_at`). Draining shortens
  that wait, but there is no priority lane.
- The shutdown sequence is verified through the stop flag and the guard (unit level), not through a real
  application-context close.

## 15. Listing indexes (Step 12)

Fixes audit finding C5. Migration `V5__listing_indexes.sql` adds three indexes; no API, query or
behaviour change, no existing index changed or dropped.

### Findings (measured on PostgreSQL 17, synthetic data: 1M shipments and ~330k exception records in one tenant)
Before V5, every tenant-scoped listing did a parallel sequential scan of the tenant's rows plus a sort:
- the default shipment listing (`createdAt desc`) took about 117 ms for page 0;
- an offset of 50,000 sorted about 40 MB on disk (about 252 ms);
- the default exception listing (ACTIVE) took about 43 ms, and ALL about 89 ms.

`ix_exception_records_listing (tenant_id, status, opened_at)` is ordered by status first, so it cannot
provide `opened_at` order for the multi-status ACTIVE and ALL listings. `uq_shipments_tenant_ref` uses the
database collation (`en_US.utf8`), so it cannot provide the `shipment_ref COLLATE "C"` order either.

### Indexes
| Index | Serves | Write cost |
|---|---|---|
| `ix_shipments_tenant_created (tenant_id, created_at)` | default listing in both directions (read backward for desc), `createdFrom`/`createdTo`, state-filtered listings | inserts only: `created_at` never changes, so ingestion's shipment updates are unaffected |
| `ix_exception_records_tenant_opened (tenant_id, opened_at)` | `status=ALL`, `RESOLVED`, deep pages | inserts only (`opened_at` never changes) |
| `ix_exception_records_active_opened (tenant_id, opened_at) WHERE status IN ('OPEN','ACKNOWLEDGED')` | the default ACTIVE listing (and with a type filter) and its count (index-only) | inserts, acknowledge and resolve (rare) |

The `shipment_ref COLLATE "C"` (and exception) tie-breakers are applied by PostgreSQL's incremental sort
within equal timestamps, so `LIMIT` stops early. Including the tie-breaker columns in the index is not
needed.

Measured afterwards:
- default shipment listing: page 0 about 0.15 ms, offset 50,000 about 95 ms;
- state-filtered page 0: 0.3 to 1.1 ms (no separate state index needed);
- createdAt range: about 0.06 ms;
- ACTIVE exception listing: about 0.13 ms; ALL: about 0.14 ms; ACTIVE count: 23 → 9 ms.

Size: 43 MB per 1M shipments; 13 MB plus 4 MB for 330k exception records. Built with a plain
`CREATE INDEX` in Flyway's transaction, which blocks writes while building (about 0.5 s per 1M shipments
on a laptop). Use `CREATE INDEX CONCURRENTLY` in a non-transactional migration for much larger production
tables.

### Deliberately not done (no evidence yet)
- Indexes for the mutable sort fields (`updatedAt`, `stateSince`, `lastOccurredAt`, `expectedDeliveryAt`)
  and `(tenant_id, state, created_at)`. Those columns change during ingestion (`updated_at` on every
  event), so these indexes would make those updates non-HOT and rewrite every shipment index.
- `(tenant_id, shipment_ref COLLATE "C")` for `sort=shipmentRef`, and exception `(tenant_id, shipment_ref)`.
- Dropping `ix_exception_records_listing` (still the best plan for single-status listings).
- Cursor (keyset) pagination. With the index, early pages are sub-millisecond and the per-request
  `count(*)` (about 43 ms per 1M rows, O(matching rows)) now dominates; OFFSET stays linear (about 0.5 s at
  offset 500,000). A backward-compatible design, if real deep-paging use appears:
  - an opt-in `cursor`/`nextCursor` pair, `sort=createdAt` and the exception listing first;
  - predicate `created_at <= :c AND (created_at < :c OR shipment_ref COLLATE "C" > :r)`, measured 0.06 ms
    at depth 50,000;
  - an opaque, versioned, validated cursor bound to the sort and filters;
  - nullable sorts stay on OFFSET.

### Verification
- `FlywayMigrationTest` checks the exact index definitions.
- `ShipmentListingIndexTest` and `ExceptionListingIndexTest` EXPLAIN exactly the SQL the repositories run
  (via a package-private `listStatement` hook). With sequential scans, bitmap scans and explicit sorts
  disabled for the transaction, the plans use the expected index with no full sort:
  - default order in both directions, deep pages, createdAt ranges and state filters;
  - ACTIVE (also with a type filter), ALL and every single status.
- An index-ordered plan keeps the C-collation tie-break.
- Removing each V5 index makes its test fail.

## 16. API-key revocation: the last active key

Invariant: the normal API never leaves a tenant without an active API key. Every request needs one and the
bootstrap command only creates new tenants, so a tenant without a key could never be recovered through the API.

`ApiKeyService.revoke(tenantId, keyId)`, in one READ COMMITTED transaction:
1. `select id from tenants where id = :tenantId for no key update`. No row: 404 (no tenant, so no key).
2. Load the key scoped to the tenant. Unknown or another tenant's id: 404, the same as today, so a caller never
   learns that another tenant's key exists or is its last.
3. Already revoked: 204 with no change (the first `revoked_at` is kept), whatever the count.
4. Count the tenant's active keys (`revoked_at is null`). At most one: 409 problem+json, nothing changes.
5. Set `revoked_at` from the clock; commit releases the lock.

Why the lock: without it two revocations of different keys can each count two active keys and update different
rows, so neither waits and both commit (write skew). Serialising every revocation of a tenant on the tenant row
means each later revocation's count, a new statement under READ COMMITTED, sees what the previous one
committed. The lock lives on `tenants`, so no migration is needed.

Why `FOR NO KEY UPDATE`: inserts that reference the tenant (keys, events, shipments, exception records) take
`FOR KEY SHARE` in their foreign-key checks; that mode conflicts with `FOR UPDATE` but not with
`FOR NO KEY UPDATE`, so only revocations queue behind each other. Issuing a key concurrently can only add an
active key; at worst a revocation is refused because the new key had not committed yet.

Out of scope: direct SQL (and test fixtures) can still revoke or delete keys; the rule is enforced in the
service, not by a database constraint.
