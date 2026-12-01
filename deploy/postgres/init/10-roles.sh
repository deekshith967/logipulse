#!/usr/bin/env bash
# Creates the two LogiPulse database roles. The official postgres image runs this once, when the data volume is
# first initialised (as the POSTGRES_USER superuser, which only this container uses).
#
#   logipulse_owner  owns the schema and runs the Flyway migrations. Not a superuser.
#   logipulse_app    what the running application connects as. It gets SELECT, INSERT and UPDATE on the
#                    application tables (granted after every migration by deploy/postgres/flyway/afterMigrate.sql),
#                    and nothing else: no DELETE, no TRUNCATE, no DDL, no access to the Flyway history.
#
# Passwords come from LOGIPULSE_OWNER_PASSWORD and LOGIPULSE_APP_PASSWORD and are passed to psql as variables
# (:'name' quoting), so they are never part of the SQL text or the log.
#
# The image runs executable *.sh files and sources the others, so the body runs in a subshell: its shell options
# never leak into the image's entrypoint either way.
(
set -euo pipefail

: "${LOGIPULSE_OWNER_PASSWORD:?LOGIPULSE_OWNER_PASSWORD is not set}"
: "${LOGIPULSE_APP_PASSWORD:?LOGIPULSE_APP_PASSWORD is not set}"

psql -v ON_ERROR_STOP=1 --no-psqlrc \
	--username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
	-v db="$POSTGRES_DB" \
	-v owner_password="$LOGIPULSE_OWNER_PASSWORD" \
	-v app_password="$LOGIPULSE_APP_PASSWORD" <<'SQL'
CREATE ROLE logipulse_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD :'owner_password';
CREATE ROLE logipulse_app   LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD :'app_password';

-- Only these two roles may connect to the application database, and nobody but the superuser to the others.
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
REVOKE CONNECT ON DATABASE postgres, template1 FROM PUBLIC;
GRANT CONNECT, TEMPORARY ON DATABASE :"db" TO logipulse_owner;
GRANT CONNECT ON DATABASE :"db" TO logipulse_app;

-- The owner role owns the public schema, where Flyway creates the tables; the app role may only use it.
ALTER SCHEMA public OWNER TO logipulse_owner;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO logipulse_app;
SQL

echo "LogiPulse roles created: logipulse_owner (migrations), logipulse_app (application)"
)
