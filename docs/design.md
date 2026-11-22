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

In the ingestion transaction (lock order: idempotency key, then shipments sorted by ref), after the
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
(V4) is the first candidate once per-tenant shipment counts make filtered listings slow.

### `GET /v1/exceptions`: not implemented (missing dependency)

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

## 9. Verified properties (seeded tests, 1000 seeds)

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
