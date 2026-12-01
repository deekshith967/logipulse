# LogiPulse dashboard (frontend)

React + TypeScript dashboard for the LogiPulse REST API. It lives in this repository next to the Spring Boot
backend and talks to it only through the public `/v1` API.

> Status: **Phase 2 complete (F1-F10)**. API client and key handling, API configuration page, application shell,
> the shipments list, shipment details (timeline, time travel), exception management, the overview dashboard,
> analytics (trends over 7, 30 or 90 days) and API-key management, with accessibility polish, a route error page
> and a frontend CI job. Since then: protected pages show a connection prompt in place instead of redirecting
> (PR #7), the analytics wording and the shipment Refresh were fixed, and events that were not applied are now
> marked in the timeline (PR #8). See `docs/progress.md`.

## Structure

```
src/
  api/        client.ts (fetch wrapper), errors.ts (ApiError from problem JSON), types.ts (API types),
              tenant.ts, shipments.ts, exceptions.ts, apiKeys.ts (endpoints), queryKeys.ts
  auth/       keyStore.ts (memory + sessionStorage), ApiKeyProvider.tsx, connection.ts (context + hook),
              RequireApiKey.tsx (pages that need a key: the page, or the connection prompt in its place),
              ConnectionRequired.tsx (that prompt; its link returns to the page after connecting)
  app/        AppProviders.tsx (TanStack Query + API key), queryClient.ts (defaults), routes.tsx (all routes)
  components/ layout/ (AppShell, Navigation), status/ (shipment state, exception type and status badges),
              charts/ (BarList: one-hue bar list; ColumnChart: Recharts columns with legend, tooltip and table view), ui/ (Button, Card, Alert, Badge, DateTime, Dialog, Drawer,
              JsonView, PageHeader, Pagination, StatTile, States, Tabs)
  features/   analytics/ (AnalyticsPage, analyticsRange: window and buckets, collect: capped newest-first scans,
              metrics: pure calculations, analyticsData: requests), overview/OverviewPage.tsx, shipments/ (ShipmentsPage, ShipmentFilters, ShipmentTable, shipmentSearch: URL <-> API query;
              detail/: ShipmentDetailPage, TimelinePanel, TimeTravelPanel, ShipmentExceptionsPanel,
              eventAnomalies: which events were not applied),
              exceptions/ (ExceptionsPage, ExceptionTable, ExceptionDetailDrawer, exceptionSearch, describeException),
              settings/ (ConnectionPage; apiKeys/: ApiKeysPage, CreateApiKeyDialog, RevokeApiKeyDialog, apiKeyRules),
              NotFoundPage.tsx, RouteErrorPage.tsx (unexpected errors and missing lazily loaded code)
  lib/        format.ts (dates), constants.ts (labels and colours), useDocumentTitle.ts, chunkLoadError.ts
  test/       setup.ts, server.ts (MSW mock API), utils.tsx
```

Tests use [MSW](https://mswjs.io) as the mock API. Any request without a handler fails the test, which is how tests
prove that a request was *not* sent (for example, a malformed key is rejected before calling the API).

## Stack

React 19 · TypeScript 6 · Vite 8 · Tailwind CSS 4 · React Router 7 · TanStack Query 5 · Recharts 3 ·
Lucide icons · Vitest 5 + Testing Library · ESLint 10 + typescript-eslint.

Versions are pinned exactly in `package.json` (each at least two weeks old when chosen) and locked in
`package-lock.json`. React Router 7 and TypeScript 6 are deliberate: React Router 8 needs Node >= 22.22, and
TypeScript 7 is not yet supported by typescript-eslint.

## Routes

| Path | Page | Needs a key |
|---|---|---|
| `/` | redirects to `/overview` | |
| `/overview` | Overview: headline figures, shipments by state, active exceptions by type, latest exceptions and shipments; refreshes every minute | yes |
| `/shipments` | Shipments list. Query: `state`, `shipmentRef`, `createdFrom`, `createdTo`, `updatedFrom`, `updatedTo`, `sort`, `page` (1-based), `size` | yes |
| `/shipments/:shipmentRef` | Shipment details. Query: `tab` (`timeline` default, `replay`, `exceptions`), `asOf` (time travel instant). The timeline marks events that were not applied (see below) | yes |
| `/exceptions` | Exceptions. Query: `status` (`ACTIVE` default, `OPEN`, `ACKNOWLEDGED`, `RESOLVED`, `ALL`), `type`, `shipmentRef`, `page`, `size` | yes |
| `/exceptions/:exceptionId` | The same list with one record open in a drawer (acknowledge, resolve) | yes |
| `/analytics` | Analytics. Query: `range` (`7d`, `30d` default, `90d`). Loaded on first visit (the chart library is a separate bundle) | yes |
| `/settings/connection` | API configuration | no |
| `/settings/api-keys` | API keys: list, create (shown once), revoke | yes |
| anything else | Page not found | no |

Without a key, a protected page keeps its address and shows a connection prompt in its place (and sends no API
request); its "Go to API configuration" link brings you back to the same page and filters after connecting. The
API-keys page also explains that a tenant's first key comes from the backend's bootstrap command, because managing
keys through the API needs an active key. URLs only
ever contain navigation state (filters, refs, ids), never the API key. The API rejects unknown or invalid query
parameters, so page URLs are parsed into typed state first: unknown or invalid values are dropped, never forwarded.

Refs containing `/` cannot be used in API paths (the server rejects an encoded slash) and the ref `summary` collides
with `/v1/shipments/summary`. The details page loads such shipments through the exact-ref list filter; their timeline
and time travel are shown as unavailable for refs with `/` (the backend offers no other route).

## Shipment details: events that were not applied

The timeline lists every stored event of a shipment, including events the state machine did not apply (for
example a scan after delivery). The timeline API has no per-event flag for this, so the timeline also loads the
shipment's ANOMALY exception records (`GET /v1/exceptions?status=ALL&type=ANOMALY&shipmentRef=...`, read-only) and
marks each event they name with a badge, such as "Not applied: After terminal", and an amber timeline dot.

- A record whose condition has cleared (later events changed how the event is classified) is ignored; a resolved
  record still counts, because resolving it does not change the event.
- `INVALID_ESTIMATED_DELIVERY` is labelled "Expected delivery not used: invalid value": that event is still applied,
  only its ETA is not.
- The records are written by the exception worker, so a marker appears once the worker has evaluated the shipment
  (usually within seconds of ingestion). The page's **Refresh** reloads them together with the header and timeline.
- At most 100 anomaly records per shipment are used (the API's page size). The header's ignored-event count is
  always exact.
- If the records cannot be loaded, the full timeline still shows, with a short note.

## Requirements

- Node.js 22 (>= 22.13; see `.nvmrc`) and npm 10.
- For real data: the LogiPulse backend on `http://localhost:8080` and an API key (see the main README for
  creating a tenant and its first key).

`.npmrc` sets `legacy-peer-deps=true`: npm 10 crashes while resolving one of Vitest's optional peers. All
required peers are listed explicitly in `package.json`.

## Commands

```powershell
npm ci              # install exactly what package-lock.json records
npm run dev         # http://localhost:5173 (proxies the API to the backend)
npm run lint        # ESLint
npm run typecheck   # TypeScript (tsc -b)
npm run test        # Vitest (jsdom)
npm run build       # type-check + production build into dist/
npm run preview     # serve dist/ on http://localhost:4173 with the same proxy
```

## Continuous integration

`.github/workflows/ci.yml` runs three jobs in parallel on every push and pull request:

- **Backend:** Maven `verify` on Java 17, with PostgreSQL 17 started by Testcontainers.
- **Frontend:** Node from `frontend/.nvmrc` (cached npm), then `npm ci`, `npm run lint`, `npm run typecheck`,
  `npm test` and `npm run build`. The tests use the mock API, so the job needs no backend, API key, `.env` file or
  secret. The lockfile records the Linux builds of every native package (Rolldown, LightningCSS, Tailwind), so
  `npm ci` works on the Ubuntu runner even though the lockfile was written on Windows.
- **Deployment images:** builds both images (including this app's web image), starts the full stack and runs
  `deploy/ci/smoke-test.sh`; see [docs/deployment.md](../docs/deployment.md).

## Accessibility

- A "Skip to content" link, landmarks, one `h1` per page and a page title per route.
- Dialogs: focus moves in, Tab stays inside, Escape closes (unless the dialog is waiting for a confirmation), focus
  returns to the opener, and the rest of the app is `inert` while a dialog is open.
- A control that is blocked for a reason (the last active key's Revoke) stays focusable with `aria-disabled` and
  announces why.
- Animations (spinners, loading skeletons, colour transitions) run only when the system allows motion
  (`motion-safe:`); busy states are also shown by `aria-busy` and disabled buttons.
- Charts have a table view and a legend with totals; chart colours are validated for colour-vision deficiencies and
  have at least 3:1 contrast on white and on the hover band.
- An unexpected error shows a plain page with "Reload" instead of a developer screen; a page whose code is missing
  after a deploy says that a newer version is available.

## Connecting to the backend

The backend has **no CORS support**, and its API-key filter also rejects CORS preflight requests, so the browser
must reach the API on the **same origin** as the page:

- **Development / preview:** Vite proxies `/v1` and `/actuator/health` to `VITE_DEV_PROXY_TARGET`
  (default `http://localhost:8080`). The app calls relative URLs such as `/v1/shipments`.
- **Production:** serve `dist/` from a reverse proxy (for example nginx or Caddy) that also forwards `/v1` and
  `/actuator/health` to Spring Boot on the same origin. Page URLs such as `/shipments/SHP-1` are client-side routes,
  so every other path must fall back to `index.html` (`vite preview` already does this). Serving the dashboard from
  a different domain would require a backend CORS change. The repository's deployment stack does all of this with
  Caddy: see [`deploy/Caddyfile`](../deploy/Caddyfile) and [docs/deployment.md](../docs/deployment.md).

Configuration lives in `.env.example` (copy to `.env.local` to override). These values are compiled into the
bundle and are **public**.

## Security rules

- The API key is entered at runtime and sent only in the `X-API-Key` header: never in a URL, never in source code
  or `VITE_` variables, never logged (`no-console` is an ESLint error).
- It is kept in memory and mirrored to `sessionStorage` (cleared when the tab closes), never in `localStorage`.
  Browser storage is readable by any script that runs on the page, so the app loads no third-party scripts and
  renders API data (event payloads, exception details) as text only.
- A LogiPulse key has full access to its tenant. A production deployment should hold keys server-side (a
  backend-for-frontend with session cookies) and set a strict Content Security Policy at the reverse proxy (the
  deployment stack's `deploy/Caddyfile` does: same-origin scripts, styles and connections only, nothing inline).

## API keys page

`/settings/api-keys` uses the existing `/v1/api-keys` endpoints (list, create, revoke); the backend is unchanged.

- **A new key's secret is shown once,** in the creation dialog: hidden by default, with Show and Copy (copying warns
  that clipboard managers may keep a copy). The dialog cannot be closed until "I have stored this key securely" is
  ticked. The secret lives only in that dialog's state: the create request is dropped from TanStack Query's mutation
  cache at once (`gcTime: 0` plus `reset()`), and it never enters the query cache, a URL, storage or a log. The
  backend sends it with `Cache-Control: no-store` and keeps only a hash.
- **"Use this key in this browser"** switches the connection to the new key (the usual rotation step for this
  browser). The key this browser uses is marked "This browser", found by its non-secret prefix.
- **The tenant's last active key cannot be revoked here.** The backend would allow it, and nothing could undo it: its
  bootstrap command creates a new tenant, never a key for an existing one. On confirming a revoke, the page fetches
  the key list again and re-checks this rule (and whether the key is this browser's) before sending anything, so a
  list that went stale cannot lead to a lockout. The protection is still frontend-only: a direct API call can revoke
  the last key.
- **Revoking this browser's own key** shows a warning first, then disconnects on purpose with an explanation on the
  connection page.
- **Backend limits, stated on the page:** any active key can create and revoke every key of the tenant (no roles or
  scopes); keys have no expiry or last-used date; revoked keys stay listed.

## Analytics: how the figures are made

The backend has no aggregation or history endpoints, so every analytics figure is built from the existing list
endpoints, and each is either exact or says how it is limited:

- **Counts** ask for one row and read `totalElements`: shipments created per day (`createdFrom`/`createdTo`, start
  included, end excluded, one request per day or week) and the current state of the shipments created in the window
  (one request per state).
- **Scans** page through a newest-first list (100 per page) and stop at the first record older than the window:
  deliveries (`state=DELIVERED&sort=stateSince,desc`; DELIVERED is terminal, so `stateSince` is the delivery time)
  and exception records (`status=ALL`, always newest-opened first). A scan stops after 20 pages (2,000 records); a
  section that hits the cap says so and how far back its figures go.
- **Time to delivery** runs from the shipment's earliest tracking event of any type (`firstOccurredAt`: the earliest
  `occurred_at` over all its events, so label creation and ETA updates count) to the delivery event. It is event
  time, not `createdAt` (when the backend first received an event), and it is not pickup-to-delivery: the list API
  has no pickup time, and reading each shipment's timeline would cost one request per delivery.
- **On time** means delivered at or before the ETA the shipment had at delivery (the ETA is frozen at that point).
  The backend's lateness grace is a server setting the API does not expose, so it is not included.
- **Exception type colours** (Stalled `#2a78d6`, Late `#eb6834`, Anomaly `#199e70`) are validated as a set: every
  pair stays distinguishable with colour-vision deficiencies and each has at least 3:1 contrast on white. Charts also
  carry a legend with totals, a tooltip naming each type and a table view, so colour is never the only cue.
- Not shown, because the API cannot answer them exactly: state counts over time (no history endpoint), deliveries by
  `updatedAt` (it changes on any later event), exceptions resolved per day (the list is ordered by opening time).
- Days are the viewer's local calendar days. At most six analytics requests run at once; figures count as fresh for
  five minutes and refresh only with the Refresh button.
