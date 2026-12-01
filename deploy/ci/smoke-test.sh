#!/usr/bin/env bash
# Smoke test of a running deployment stack (deploy/compose.yaml), used by CI after "docker compose up --wait".
# It checks the web server, the API through it, and that the backend works under the restricted logipulse_app
# database role, which a backend change needing more privileges (for example a DELETE) would break.
#
# It creates a tenant named "Smoke" with test data, so run it only against a throwaway stack, never one with real
# data. The API key exists only in a shell variable and is never printed.
#
# Settings (environment variables):
#   COMPOSE_ARGS  arguments that select the stack (default: -f deploy/compose.yaml)
#   ENV_FILE      the stack's settings file, for the app role's password (default: deploy/.env)
#   BASE_URL      the web server (default: http://127.0.0.1:8088)
set -uo pipefail
export MSYS_NO_PATHCONV=1 # Git Bash on Windows: keep container paths as they are

COMPOSE_ARGS=${COMPOSE_ARGS:--f deploy/compose.yaml}
ENV_FILE=${ENV_FILE:-deploy/.env}
BASE_URL=${BASE_URL:-http://127.0.0.1:8088}
# shellcheck disable=SC2086 # COMPOSE_ARGS is a list of arguments
dc() { docker compose $COMPOSE_ARGS "$@"; }

passed=0
failed=0
check() { # name, actual, expected
	if [ "$2" = "$3" ]; then
		echo "[PASS] $1"
		passed=$((passed + 1))
	else
		echo "[FAIL] $1: expected '$3', got '$2'"
		failed=$((failed + 1))
	fi
}
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
header() { curl -s -D - -o /dev/null "$BASE_URL$1" | tr -d '\r' | grep -i "^$2:" | head -1 | cut -d' ' -f2-; }

# --- web server
check "health through the web server" "$(status "$BASE_URL/actuator/health")" 200
check "other actuator paths are private" "$(status "$BASE_URL/actuator/env")" 404
check "client-side route serves the app" "$(status "$BASE_URL/shipments/SMOKE-1")" 200
check "Content Security Policy" "$(header / content-security-policy)" \
	"default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; connect-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; object-src 'none'"
check "X-Content-Type-Options" "$(header / x-content-type-options)" nosniff

# --- API key
check "API without a key" "$(status "$BASE_URL/v1/tenant")" 401
key=$(dc run --rm -T backend --spring.profiles.active=bootstrap --tenant-name=Smoke --key-label=smoke 2>&1 |
	grep -oE 'lp_[0-9a-f]{8}_[A-Za-z0-9_-]{43}' | head -1)
check "bootstrap printed a key" "$([ -n "$key" ] && echo yes || echo no)" yes
api() { curl -s -H "X-API-Key: $key" "$@"; }
check "API with the key" "$(api -o /dev/null -w '%{http_code}' "$BASE_URL/v1/tenant")" 200

# --- writes as logipulse_app
code=$(api -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -H 'Idempotency-Key: smoke-1' \
	--data '{"events":[{"shipmentRef":"SMOKE-1","eventType":"PICKED_UP","occurredAt":"2026-01-05T08:00:00Z"},{"shipmentRef":"SMOKE-1","eventType":"IN_TRANSIT","occurredAt":"2026-01-05T12:00:00Z"}]}' \
	"$BASE_URL/v1/events")
check "ingest events" "$code" 200
check "shipment state derived" "$(api "$BASE_URL/v1/shipments/SMOKE-1" | grep -oE '"state":"[A-Z_]+"')" '"state":"IN_TRANSIT"'
second=$(api -X POST -H 'Content-Type: application/json' --data '{"label":"smoke-second"}' "$BASE_URL/v1/api-keys" |
	grep -oE '"id":"[0-9a-f-]{36}"' | head -1 | cut -d'"' -f4)
check "create a key" "$([ -n "$second" ] && echo yes || echo no)" yes
check "revoke that key" "$(api -o /dev/null -w '%{http_code}' -X DELETE "$BASE_URL/v1/api-keys/$second")" 204
own=$(api "$BASE_URL/v1/api-keys" | grep -oE '"id":"[0-9a-f-]{36}"[^}]*"revokedAt":null' | grep -oE '[0-9a-f-]{36}' | head -1)
check "last active key cannot be revoked" "$(api -o /dev/null -w '%{http_code}' -X DELETE "$BASE_URL/v1/api-keys/$own")" 409
key=""

# --- database privileges of logipulse_app
app_password=$(grep '^LOGIPULSE_APP_PASSWORD=' "$ENV_FILE" | cut -d= -f2-)
db_name=$(grep '^POSTGRES_DB=' "$ENV_FILE" | cut -d= -f2-)
as_app() { dc exec -T -e PGPASSWORD="$app_password" db psql -h 127.0.0.1 -U logipulse_app -d "${db_name:-logipulse}" -XAtq -c "$1" 2>&1; }
for sql in "delete from shipments" "truncate tenants" "create table smoke(i int)" "update events set location = location"; do
	check "app role refused: $sql" "$(as_app "$sql" | grep -c 'permission denied')" 1
done
# Expected privileges per table: S(elect) I(nsert) U(pdate) D(elete) T(runcate), 1 = granted.
unexpected=$(as_app "
	select coalesce(string_agg(t || '=' || p, ' '), '') from (
		select tablename as t,
			'S' || has_table_privilege(tablename, 'SELECT')::int || 'I' || has_table_privilege(tablename, 'INSERT')::int ||
			'U' || has_table_privilege(tablename, 'UPDATE')::int || 'D' || has_table_privilege(tablename, 'DELETE')::int ||
			'T' || has_table_privilege(tablename, 'TRUNCATE')::int as p
		from pg_tables where schemaname = 'public') x
	where p <> case t when 'flyway_schema_history' then 'S0I0U0D0T0' when 'events' then 'S1I1U0D0T0' else 'S1I1U1D0T0' end")
check "app role privileges on every table" "$unexpected" ""
check "no permission errors in the backend log" "$(dc logs --no-color backend 2>&1 | grep -ci 'permission denied')" 0
app_password=""

echo "== $passed passed, $failed failed"
[ "$failed" -eq 0 ]
