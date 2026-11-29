# LogiPulse dashboard (frontend)

React + TypeScript dashboard for the LogiPulse REST API. It lives in this repository next to the Spring Boot
backend and talks to it only through the public `/v1` API.

> Status: **F1 scaffold**. Toolchain, design tokens and a static shell preview. The API connection,
> navigation and pages follow in the next steps (see `docs/progress.md`).

## Stack

React 19 · TypeScript 6 · Vite 8 · Tailwind CSS 4 · React Router 7 · TanStack Query 5 · Recharts 3 ·
Lucide icons · Vitest 5 + Testing Library · ESLint 10 + typescript-eslint.

Versions are pinned exactly in `package.json` (each at least two weeks old when chosen) and locked in
`package-lock.json`. React Router 7 and TypeScript 6 are deliberate: React Router 8 needs Node >= 22.22, and
TypeScript 7 is not yet supported by typescript-eslint.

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
- **Production:** serve `dist/` from a reverse proxy (for example nginx or Caddy) that also forwards `/v1` to
  Spring Boot on the same origin. Serving the dashboard from a different domain would require a backend CORS
  change.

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
