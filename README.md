# logipulse
Multi-tenant shipment visibility and exception management backend (Java, Spring Boot, PostgreSQL). Idempotent event ingestion, event-time state derivation, rules engine.

## API overview

All routes are under `/v1` and require an API key in the `X-API-Key` header; every operation is scoped to
the key's tenant. Errors are `application/problem+json`. Full specifications (parameters, examples,
semantics) are in [docs/design.md](docs/design.md).

| Route | Purpose |
|---|---|
| `GET /v1/tenant` | The authenticated tenant |
| `GET`, `POST /v1/api-keys`; `GET`, `DELETE /v1/api-keys/{id}` | List, issue, inspect and revoke the tenant's API keys |
| `POST /v1/events` | Idempotent batch ingestion of tracking events (`Idempotency-Key` header required) |
| `GET /v1/shipments` | Shipment listing with filters, paging and deterministic sorting |
| `GET /v1/shipments/summary` | Counts by state and other aggregates |
| `GET /v1/shipments/{shipmentRef}` | Current shipment projection |
| `GET /v1/shipments/{shipmentRef}/timeline` | Immutable event timeline in the agreed fold order |
| `GET /v1/shipments/{shipmentRef}/state?asOf=` | Historical state replayed from the event log |
| `GET /v1/exceptions`, `GET /v1/exceptions/{id}` | Exception records (STALLED, LATE, ANOMALY) |
| `POST /v1/exceptions/{id}/acknowledge`, `POST /v1/exceptions/{id}/resolve` | Explicit exception lifecycle |

Tenants and their first API key are created with the one-shot `bootstrap` profile:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=bootstrap" "-Dspring-boot.run.arguments=--tenant-name=Acme"
```

Progress and design decisions: [docs/progress.md](docs/progress.md).
