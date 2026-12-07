#!/bin/sh
# Runs once, on an empty data volume (docker-entrypoint-initdb.d). Database-per-service (I7):
# auth-service gets its own role and database, and nobody else may connect to it.
# Changing AUTH_DB_PASSWORD later does NOT update the role: recreate the volume or ALTER ROLE.
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres -v pw="$AUTH_DB_PASSWORD" <<'SQL'
CREATE ROLE auth LOGIN PASSWORD :'pw';
CREATE DATABASE authdb OWNER auth;
REVOKE ALL ON DATABASE authdb FROM PUBLIC;
SQL
