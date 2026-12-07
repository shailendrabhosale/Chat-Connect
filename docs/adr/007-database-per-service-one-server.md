# ADR-007: Database per service on one PostgreSQL server

- **Status:** Accepted · **approved by the owner 2026-12-07** (IRREVERSIBLE gate, MP §5) · P3.C1
- **Resolves (MP §7):** DB-per-service vs one laptop → one PG server, a separate DB + credentials per service locally.

## Context
I7 forbids any service touching another's tables. auth-service already has `authdb` (ADR-025), and chat-service is the second stateful service. The laptop budget (ADR-004) argues against one server per service.

## Options
- **(a) One server, a database + role per service** (chosen).
- (b) One database with a schema per service: a single misplaced `search_path` or a cross-schema join silently breaks I7.
- (c) A PostgreSQL container per service: ~75 MB idle each for no isolation gain locally.

## Decision
- One `postgres:16-alpine` server. Each service gets **its own database owned by its own login role** (`auth`/`authdb`, `chat`/`chatdb`), with `NOSUPERUSER NOCREATEDB NOCREATEROLE`, and **`CONNECT` revoked from PUBLIC** on every service database. **No cross-database foreign keys:** other services' ids (e.g. user ids in chat) are stored as plain `uuid` and validated through APIs.
- **Bootstrap:** a one-shot `db-init` compose service runs `postgres/bootstrap.sh` on **every** `up`, replacing the first-boot-only `docker-entrypoint-initdb.d` script, and is **idempotent**:
  - creates each role if missing and syncs its password from `.env` (which fixes ADR-025's "a changed password doesn't update the role");
  - creates the database if missing (`\gexec`, since `CREATE DATABASE` can't run in a `DO` block);
  - revokes PUBLIC.

  It never drops or rewrites data. App services wait for it with `condition: service_completed_successfully`.
- New service DB = one line in `bootstrap.sh` + one key in `.env`. `smoke-core.sh` appends missing keys with random values and never changes existing ones. Compose fails fast with an actionable message if a key is missing.

## Evidence (2026-12-07)
| Check | Result |
|---|---|
| your **existing** volume (created 07:40, holds `authdb`) | gained `chatdb` + role `chat`; `authdb` kept its 4 Flyway migrations; nothing wiped |
| fresh volume (throwaway compose project, then removed) | `authdb owner=auth`, `chatdb owner=chat` |
| isolation (`has_database_privilege`) | `auth->authdb=true auth->chatdb=false chat->authdb=false chat->chatdb=true` (asserted by `smoke-core.sh`) |

## Consequences
- **+** Adding service databases never requires wiping data. Role passwords follow `.env`.
- **−** One server is a shared fate: CPU, memory and connections are shared, and an outage takes every service down. Prod scaling path: separate instances per service.
- **−** Compose's `up --wait db-init` (naming the one-shot) fails with "exited (0)", even though the bootstrap succeeded. Plain `up --wait` works; the compose header says so.
