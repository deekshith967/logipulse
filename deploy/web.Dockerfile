# LogiPulse web image: the dashboard, built for production, served by Caddy, which also forwards the API on the
# same origin (the backend has no CORS support) and sets the security headers. Build from the repository root:
#
#   docker build -f deploy/web.Dockerfile -t logipulse-web .
#
# The build context is limited by deploy/web.Dockerfile.dockerignore. No API key or secret is used at build time:
# VITE_ values end up in the public bundle, and VITE_API_BASE_URL stays empty (same origin).

# Base images pinned by digest: Node 22.23.5 (frontend/.nvmrc: 22, engines >= 22.13) and Caddy 2.11.9.
ARG NODE_IMAGE=node:22-bookworm-slim@sha256:be979e5523c76fa4d5ca4ebd3099078f220aa47ec39c48ad5b5df9314debd6eb
ARG CADDY_IMAGE=caddy:2-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0

# ---------------------------------------------------------------------------------------------- build
FROM ${NODE_IMAGE} AS build
WORKDIR /frontend

# Dependencies exactly as locked (the npm cache is a build cache mount, reused across builds).
COPY frontend/package.json frontend/package-lock.json frontend/.npmrc ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund

COPY frontend/index.html frontend/vite.config.ts frontend/tsconfig.json frontend/tsconfig.app.json frontend/tsconfig.node.json ./
COPY frontend/src ./src
# Type-check and build; source maps are not shipped (they would expose the source code).
RUN npm run build && find dist -name '*.map' -delete

# ---------------------------------------------------------------------------------------------- runtime
FROM ${CADDY_IMAGE}

# Run as an unprivileged user. The caddy binary carries the capability to bind ports 80 and 443; /data (TLS
# certificates) and /config are the image's writable state and belong to that user.
RUN addgroup -S -g 10002 caddy && adduser -S -D -H -u 10002 -G caddy caddy \
    && chown -R caddy:caddy /data /config

COPY deploy/Caddyfile /etc/caddy/Caddyfile
COPY --from=build /frontend/dist /srv

USER caddy
EXPOSE 80 443
