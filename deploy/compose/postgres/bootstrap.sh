#!/bin/sh
# Idempotent database bootstrap (ADR-007). Runs on every `docker compose up` via the db-init
# one-shot service, against existing and fresh volumes alike:
#   - creates each service's role if missing and (re)syncs its password from .env,
#   - creates the service's database (owned by that role) if missing,
#   - revokes CONNECT from PUBLIC (I7: no service can open another's database).
# It never drops or rewrites data.
set -eu

bootstrap() { # role database password
  psql -v ON_ERROR_STOP=1 --quiet --dbname postgres -v role="$1" -v db="$2" -v pw="$3" <<'SQL'
SELECT format('CREATE ROLE %I LOGIN', :'role')
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role') \gexec
SELECT format('ALTER ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'role', :'pw') \gexec
SELECT format('CREATE DATABASE %I OWNER %I', :'db', :'role')
 WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db') \gexec
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'db') \gexec
SQL
  echo "db-init: $2 (role $1) ready"
}

bootstrap auth authdb "$AUTH_DB_PASSWORD"
bootstrap chat chatdb "$CHAT_DB_PASSWORD"
