# Deployment

LogiPulse ships as two container images and one Compose file that runs them with PostgreSQL:

```
browser ──HTTP(S)──▶ web (Caddy 2) ──/v1, /actuator/health──▶ backend (Spring Boot) ──▶ db (PostgreSQL 17)
                     serves the dashboard                      port 8080, not published     not published
```

The dashboard and the API are served on **one origin** by the web server, because the backend has no CORS support.
Only the web server is reachable from outside the Docker network.

| File | What it is |
|---|---|
| [`Dockerfile`](../Dockerfile), [`.dockerignore`](../.dockerignore) | Backend image |
| [`deploy/web.Dockerfile`](../deploy/web.Dockerfile), [`deploy/web.Dockerfile.dockerignore`](../deploy/web.Dockerfile.dockerignore) | Web image: the built dashboard and Caddy |
| [`deploy/Caddyfile`](../deploy/Caddyfile) | Web server configuration: routing, security headers, Content Security Policy |
| [`deploy/compose.yaml`](../deploy/compose.yaml) | The full stack (project name `logipulse-stack`) |
| [`deploy/.env.example`](../deploy/.env.example) | Settings and passwords template (copy to `deploy/.env`) |
| [`deploy/postgres/init/10-roles.sh`](../deploy/postgres/init/10-roles.sh) | Creates the database roles when the database is first initialised |
| [`deploy/postgres/flyway/afterMigrate.sql`](../deploy/postgres/flyway/afterMigrate.sql) | Grants the application role its privileges after every migration |

This stack is separate from the development database in the repository root (`docker-compose.yml`, project
`logipulse`): different project, containers, network and volumes. Both can exist on one machine; the stack's web
server uses port 8088 by default, so it does not clash with the development backend (8080) or Vite (5173).

## Requirements

- Docker Engine with Compose v2 and BuildKit (Docker Desktop includes both). Tested with Docker 29.8 and Compose
  5.6 from the command line on Windows (Linux containers).
- Internet access while building: base images, Maven dependencies and npm packages are downloaded.
- About 1 GB of memory for the three containers at rest.

No JDK, Node.js or Maven is needed on the host: both images build from source inside Docker. Tests are not run
during the image build (the integration tests need Docker themselves); CI runs them on every push.

CI also builds both images on every push and pull request, starts this stack with throwaway passwords and runs
[`deploy/ci/smoke-test.sh`](../deploy/ci/smoke-test.sh): the web server's routing and headers, the API through it,
and the backend's writes under `logipulse_app`, plus that role's exact privileges. A backend change that needs a
privilege the role lacks fails there instead of in a deployment. The script creates a tenant with test data, so
run it only against a throwaway stack.

## Quick start (this machine)

Run these from the repository root.

1. Create the settings file and set the three passwords (each different and long):

   ```powershell
   Copy-Item deploy/.env.example deploy/.env
   ```

   Edit `deploy/.env` and replace every `change-me`. Either of these prints a suitable random value:

   ```powershell
   $b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); [Convert]::ToBase64String($b)
   ```

   or `openssl rand -base64 32` in Git Bash or Linux. `deploy/.env` is git-ignored; never commit it. Compose reads it automatically, because it sits
   next to `compose.yaml`.

2. Build and start the stack (the first build takes a few minutes):

   ```powershell
   docker compose -f deploy/compose.yaml up -d --build --wait
   ```

   `--wait` returns once the database and backend report healthy. On first start the database creates the roles,
   and the backend applies the Flyway migrations.

3. Create a tenant and its first API key:

   ```powershell
   docker compose -f deploy/compose.yaml run --rm backend --spring.profiles.active=bootstrap --tenant-name=Acme --key-label=initial
   ```

   The key is printed **once**; store it in a password manager. Every run creates a new tenant. Further keys are
   created in the dashboard (API keys page) or through the API.

4. Open <http://localhost:8088/settings/connection>, paste the key and select **Connect**.

5. Optional demo data, through the web server:

   ```powershell
   .\scripts\seed-demo-data.ps1 -BaseUrl http://localhost:8088
   ```

Useful commands:

```powershell
docker compose -f deploy/compose.yaml ps
docker compose -f deploy/compose.yaml logs -f backend
docker compose -f deploy/compose.yaml stop
docker compose -f deploy/compose.yaml up -d
```

`stop` keeps everything; `down` removes the containers and network but keeps the data volumes. Never add `-v` to
`down` unless you intend to delete the database.

## Settings (`deploy/.env`)

| Variable | Default | Purpose |
|---|---|---|
| `POSTGRES_DB` | `logipulse` | Database name |
| `POSTGRES_SUPERUSER` | `postgres` | Superuser, used only inside the database container |
| `POSTGRES_SUPERUSER_PASSWORD` | (required) | Its password |
| `LOGIPULSE_OWNER_PASSWORD` | (required) | Password of `logipulse_owner` (runs the migrations) |
| `LOGIPULSE_APP_PASSWORD` | (required) | Password of `logipulse_app` (the running application) |
| `HTTP_BIND` | `127.0.0.1` | Host address the web server is published on |
| `HTTP_PORT` | `8088` | Host port of the web server |
| `SITE_ADDRESS` | `:80` | `:80` serves plain HTTP; a domain name turns on automatic HTTPS (see below) |
| `LOGIPULSE_TAG` | `local` | Tag of the locally built images (`logipulse-backend`, `logipulse-web`) |

The three passwords are applied when the database volume is **first created**. Changing them in `deploy/.env`
afterwards does not change them in the database; see [Changing a database password](#changing-a-database-password).

Backend settings such as the exception thresholds (`logipulse.exceptions.*`, see [design.md](design.md) §10) can be
added to the backend's `environment` in `compose.yaml` in environment-variable form, for example
`LOGIPULSE_EXCEPTIONS_LATEGRACE: 30m`. Extra JVM options go there too, as `JAVA_TOOL_OPTIONS` (for example
`JAVA_TOOL_OPTIONS: -Xss512k`); it is deliberately not a `deploy/.env` setting, because Compose would also pick up
a `JAVA_TOOL_OPTIONS` variable from the shell that runs it.

## Database roles

The application does not connect as the database owner or as a superuser:

| Role | Used by | Can |
|---|---|---|
| `postgres` (superuser) | the database container only (initialisation, maintenance, backups) | everything |
| `logipulse_owner` | Flyway, at every backend start | owns the `public` schema and every table; runs migrations |
| `logipulse_app` | the running backend | `SELECT`, `INSERT`, `UPDATE` on the application tables; `SELECT`, `INSERT` only on `events` |

- `logipulse_app` cannot delete, truncate, create, alter or drop anything, cannot create temporary tables and cannot
  read the Flyway history. The application never deletes rows (API keys are revoked, exceptions resolved), and its
  row locks (`FOR UPDATE`, `FOR NO KEY UPDATE`, `FOR SHARE`) are covered by `UPDATE`.
- Neither LogiPulse role is a superuser or may create databases or roles. Only these two roles may connect to the
  LogiPulse database, and nobody but the superuser to the `postgres` and `template1` databases.
- Every TCP connection needs a SCRAM password, including from inside the database container.
- The grants live in `deploy/postgres/flyway/afterMigrate.sql`, a Flyway callback that runs as the owner after
  every migration (every backend start), so tables added by future migrations get the same privileges. A new table
  that the application must not update needs its own `REVOKE` line there, like `events`.
- The backend receives only the owner and application passwords, never the superuser's.

### Changing a database password

```powershell
docker compose -f deploy/compose.yaml exec db psql -U postgres -d logipulse -c "\password logipulse_app"
```

`\password` prompts for the new password (it is not echoed or logged). Then put the same value in
`deploy/.env` and recreate the backend: `docker compose -f deploy/compose.yaml up -d backend`. The same works for
`logipulse_owner` and `postgres`.

## A public server with HTTPS

Caddy obtains and renews a certificate automatically when `SITE_ADDRESS` is a domain name. The domain's DNS must
point to the server, and ports 80 and 443 must be reachable from the internet.

1. In `deploy/.env`: `SITE_ADDRESS=logipulse.example.com`.
2. Publish ports 80 and 443 instead of the local-only port, with an override file such as `deploy/compose.tls.yaml`:

   ```yaml
   services:
     web:
       ports: !override
         - "80:80"
         - "443:443"
   ```

3. Start with both files: `docker compose -f deploy/compose.yaml -f deploy/compose.tls.yaml up -d --build --wait`.

Over HTTPS the web server also sends `Strict-Transport-Security` (one year) and adds `upgrade-insecure-requests` to
the Content Security Policy; plain HTTP requests are redirected to HTTPS. Certificates are kept in the
`caddy_data` volume. This path has not been tested in this repository (it needs a public domain).

**Behind an existing reverse proxy or load balancer** that terminates TLS: keep `SITE_ADDRESS=:80`, point the proxy
at the published port, and set `Strict-Transport-Security` at that proxy (Caddy sees plain HTTP and does not send
it). Do not add an access log that records the `X-API-Key` header.

## What the web server does

- `/v1/*` and exactly `/actuator/health` go to the backend; every other `/actuator` path returns 404.
- `/assets/*` (content-hashed file names) are cached for a year; everything else falls back to `index.html`
  (client-side routes such as `/shipments/SHP-1`) and is revalidated on every load, so a new version is picked up
  at once.
- Security headers on every response: a strict Content Security Policy (everything from the page's own origin only,
  nothing inline, no framing), `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`,
  `X-Frame-Options: DENY`, `Permissions-Policy`, `Cross-Origin-Opener-Policy` and `Cross-Origin-Resource-Policy`;
  no `Server` header.
- Request bodies over 1 MiB are rejected at the edge (the backend has the same limit).
- zstd/gzip compression; no source maps are shipped.
- No access log (Caddy would record request headers, including the API key) and no admin API.

## Containers

| | Backend | Web | Database |
|---|---|---|---|
| Base image (pinned by digest) | Eclipse Temurin 17 JRE, Ubuntu 24.04 | Caddy 2 (Alpine) | `postgres:17` |
| Size | about 515 MB | about 90 MB | |
| User | uid 10001 | uid 10002 | `postgres` |
| Root file system | read-only (`/tmp` in memory) | read-only (`/tmp` in memory) | writable |
| Linux capabilities | none | only `NET_BIND_SERVICE` (Caddy's binary requires it to start) | image default |
| `no-new-privileges` | yes | yes | yes |
| Health check | `/actuator/health` | (none) | `pg_isready` |
| Published port | none | `127.0.0.1:8088` | none |

The JVM runs in UTC and may use up to 75% of the container's memory for its heap (`-XX:MaxRAMPercentage=75`).
`compose.yaml` sets no memory limit, so that is 75% of the Docker host's (or Docker Desktop VM's) memory; the backend
uses about 500 MB at rest. To cap it, add `mem_limit` (for example `mem_limit: 1g`) to the backend service. On stop, the
backend finishes in-flight requests and lets the exception worker complete its current evaluation; Compose waits up
to 45 seconds. Container logs are capped at 5 files of 10 MB per service.

The images can also be built on their own:

```powershell
docker build -t logipulse-backend .
docker build -f deploy/web.Dockerfile -t logipulse-web .
```

Neither image contains configuration or secrets; the backend is configured entirely with environment variables
(`SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_FLYWAY_USER`, ...).
Base images are pinned by digest for reproducible builds; update them deliberately by changing the `ARG` lines at
the top of each Dockerfile.

## Upgrading

```powershell
git pull
docker compose -f deploy/compose.yaml up -d --build --wait
```

Take a backup first. The backend applies any new migrations as `logipulse_owner` when it starts, and the grants
callback runs again. The dashboard's `index.html` is never cached, so browsers load the new version on the next
page load (a page whose code was replaced asks the user to reload).

## Backup and restore

Back up with the superuser, inside the database container (custom format, compressed), then copy the file out.
The file never passes through the shell, so this works the same in PowerShell, cmd and bash:

```powershell
docker compose -f deploy/compose.yaml exec db pg_dump -U postgres -Fc -f /tmp/logipulse.dump logipulse
docker compose -f deploy/compose.yaml cp db:/tmp/logipulse.dump ./logipulse.dump
docker compose -f deploy/compose.yaml exec db rm /tmp/logipulse.dump
```

Restore into a **new, empty** stack: fresh volumes (so the roles script has created both roles) and only the
database started:

```powershell
docker compose -f deploy/compose.yaml up -d --wait db
docker compose -f deploy/compose.yaml cp ./logipulse.dump db:/tmp/logipulse.dump
docker compose -f deploy/compose.yaml exec db pg_restore -U postgres -d logipulse --exit-on-error /tmp/logipulse.dump
docker compose -f deploy/compose.yaml exec db rm /tmp/logipulse.dump
docker compose -f deploy/compose.yaml up -d --wait
```

The dump keeps table ownership by `logipulse_owner`; the backend's grants callback re-applies the application
role's privileges when it starts. Keep dumps as safe as the database: they contain the tenants' data and the API
key hashes.

## Known limits

- **API keys in the browser.** The dashboard keeps the key in memory and that tab's session storage. The Content
  Security Policy stops inline and third-party scripts, but a key-holding browser remains the weak point; a
  backend-for-frontend with server-side sessions would remove it.
- **No rate limiting** at the web server or the backend.
- **Secrets as environment variables.** The passwords in `deploy/.env` are visible to anyone who can run
  `docker inspect` on the host (who can control Docker anyway). Docker secrets or an external secret store would be
  the next step.
- **Idempotency records never expire**, so the database grows with ingestion traffic.
- **One backend instance** is what has been tested. Running several replicas is not covered here.
- **HTTPS** has not been tested in this repository (see above).
