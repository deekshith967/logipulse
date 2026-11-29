# LogiPulse dashboard (frontend)

React + TypeScript dashboard for the LogiPulse REST API. It lives in this repository next to the Spring Boot
backend and talks to it only through the public `/v1` API.

> Status: **F7**. API client and key handling, API configuration page, application shell, the shipments list,
> shipment details (timeline, time travel), exception management (status tabs, filters, detail drawer,
> acknowledge, resolve) and the **overview dashboard** (headline figures, shipments by state, active exceptions by
> type, latest activity). Analytics is a placeholder until F8 (see `docs/progress.md`).

## Structure

```
src/
  api/        client.ts (fetch wrapper), errors.ts (ApiError from problem JSON), types.ts (API types),
              tenant.ts, shipments.ts, exceptions.ts (endpoints), queryKeys.ts
  auth/       keyStore.ts (memory + sessionStorage), ApiKeyProvider.tsx, connection.ts (context + hook),
              RequireApiKey.tsx (pages that need a key; returns to the page after connecting)
  app/        AppProviders.tsx (TanStack Query + API key), queryClient.ts (defaults), routes.tsx (all routes)
  components/ layout/ (AppShell, Navigation), status/ (shipment state, exception type and status badges),
              charts/BarList.tsx (one-hue bar list), ui/ (Button, Card, Alert, Badge, DateTime, Drawer, JsonView,
              PageHeader, Pagination, StatTile, States, Tabs)
  features/   overview/OverviewPage.tsx, shipments/ (ShipmentsPage, ShipmentFilters, ShipmentTable, shipmentSearch: URL <-> API query;
              detail/: ShipmentDetailPage, TimelinePanel, TimeTravelPanel, ShipmentExceptionsPanel),
              exceptions/ (ExceptionsPage, ExceptionTable, ExceptionDetailDrawer, exceptionSearch, describeException),
              settings/ConnectionPage.tsx, NotFoundPage.tsx, placeholders/ (analytics, built in F8)
  lib/        format.ts (dates), constants.ts (labels and colours), useDocumentTitle.ts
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
| `/shipments/:shipmentRef` | Shipment details. Query: `tab` (`timeline` default, `replay`, `exceptions`), `asOf` (time travel instant) | yes |
| `/exceptions` | Exceptions. Query: `status` (`ACTIVE` default, `OPEN`, `ACKNOWLEDGED`, `RESOLVED`, `ALL`), `type`, `shipmentRef`, `page`, `size` | yes |
| `/exceptions/:exceptionId` | The same list with one record open in a drawer (acknowledge, resolve) | yes |
| `/analytics` | Analytics (F8) | yes |
| `/settings/connection` | API configuration | no |
| anything else | Page not found | no |

Without a key, a protected page sends you to API configuration and brings you back after connecting. URLs only
ever contain navigation state (filters, refs, ids), never the API key. The API rejects unknown or invalid query
parameters, so page URLs are parsed into typed state first: unknown or invalid values are dropped, never forwarded.

Refs containing `/` cannot be used in API paths (the server rejects an encoded slash) and the ref `summary` collides
with `/v1/shipments/summary`. The details page loads such shipments through the exact-ref list filter; their timeline
and time travel are shown as unavailable for refs with `/` (the backend offers no other route).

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

## Connecting to the backend

The backend has **no CORS support**, and its API-key filter also rejects CORS preflight requests, so the browser
must reach the API on the **same origin** as the page:

- **Development / preview:** Vite proxies `/v1` and `/actuator/health` to `VITE_DEV_PROXY_TARGET`
  (default `http://localhost:8080`). The app calls relative URLs such as `/v1/shipments`.
- **Production:** serve `dist/` from a reverse proxy (for example nginx or Caddy) that also forwards `/v1` and
  `/actuator/health` to Spring Boot on the same origin. Page URLs such as `/shipments/SHP-1` are client-side routes,
  so every other path must fall back to `index.html` (`vite preview` already does this). Serving the dashboard from
  a different domain would require a backend CORS change.

Configuration lives in `.env.example` (copy to `.env.local` to override). These values are compiled into the
bundle and are **public**.

## Security rules

- The API key is entered at runtime and sent only in the `X-API-Key` header: never in a URL, never in source code
  or `VITE_` variables, never logged (`no-console` is an ESLint error).
- It is kept in memory and mirrored to `sessionStorage` (cleared when the tab closes), never in `localStorage`.
  Browser storage is readable by any script that runs on the page, so the app loads no third-party scripts and
  renders API data (event payloads, exception details) as text only.
- A LogiPulse key has full access to its tenant. A production deployment should hold keys server-side (a
  backend-for-frontend with session cookies) and set a strict Content Security Policy at the reverse proxy.
