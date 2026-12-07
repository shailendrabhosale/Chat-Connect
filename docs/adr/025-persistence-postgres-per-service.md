# ADR-025: Persistence: PostgreSQL per service, JdbcClient + Flyway

- **Status:** Accepted · 2026-12-07 · P2.C1
- **Numbering:** architecture §8 asks for a persistence ADR at P2.C1, and MP §7 assigns none, so this takes the next free number. ADR-007 (one PG server, a database + role per service) is still due at P3.C1, when a second service needs a database; this ADR applies that pattern to auth-service first.
- **Closes:** DEBT-6 (deadline nesting).

## Context
auth-service is the first stateful service. It needs a schema with enforced invariants, migrations, a Testcontainers base, and DB timeouts that fit inside the gateway's 5 s (architecture §5.1).

## Options
- **Spring Data JPA/Hibernate:** less SQL to write, but row locks, `RETURNING` and keyset paging (P3) get indirect, and lazy-loading/flush surprises land on the hot path.
- **JdbcClient + Flyway** (chosen): explicit SQL, versioned migrations, nothing hidden.
- **Liquibase:** more features than a SQL-first, single-database-type project needs.

## Decision
- **PostgreSQL 16** (`postgres:16-alpine`, 16.16): one server locally, with **one database + role per service**. Role `auth` owns `authdb`, and `CONNECT` is revoked from PUBLIC (I7). The roles are created by a one-time init script on an empty volume.
- **Flyway 11** (`flyway-core` + `flyway-database-postgresql`, required since Flyway 10) runs at startup, with migrations in `db/migration`.
- **`users`** (V1): `id uuid` PK, `email text`, `created_at timestamptz`. The invariants are **constraints**:
  - `UNIQUE (email)`;
  - `CHECK (email = lower(email))`;
  - length 3–254;
  - the id must be UUIDv7: version nibble 7 and RFC variant.

  The app generates the id (`UuidV7`: 48-bit ms timestamp + 74 random bits; PG 16 has no built-in v7) and lowercases emails with `Locale.ROOT`.
- **Timeouts:** Hikari `connection-timeout` **1 s** (pool acquire), pgjdbc `options=-c statement_timeout=3000`, `connectTimeout` 2 s, `socketTimeout` 4 s. Acquire 1 s + statement 3 s stays inside the gateway's 5 s.
- **Readiness = `readinessState` + `db`; liveness stays process-only.**
- **Secrets:** the passwords come from `deploy/compose/.env` (gitignored, mode 600). `smoke-core.sh` generates it with random values on first run (I11).
- **Local port 15432**, because a PostgreSQL 18 on the Windows host owns 5432. In-network it's `postgres:5432`.
- **Tests:** Spring-context tests that need the DB are `*IT` (failsafe), sharing `TestcontainersConfiguration` (`@ServiceConnection`, the same image as compose). `./mvnw test` needs no Docker.

## Evidence (2026-12-07)
| Check | Result |
|---|---|
| `UsersSchemaIT` (6) | V1 applied; mixed-case email stored lowercase; duplicate ignoring case → `DuplicateKeyException`; raw uppercase insert → `users_email_lowercase`; v4 id → `users_id_uuidv7` |
| `pg_sleep(10)` | cut at 3.0 s → `QueryTimeoutException` (`SHOW statement_timeout` = `3s`) |
| compose AT (`smoke-core.sh`) | postgres healthy, Flyway "Successfully applied 1 migration", auth readiness UP, PUBLIC can't connect to authdb |
| Postgres stopped | auth readiness **503 DOWN in 1.03 s**, liveness UP; recovers when PG returns |
| memory | postgres idle 73 MiB (limit 256 MiB); the whole core stack ≈ 0.6 GiB |

## Consequences
- **+** The invariants hold even for writes that bypass the repository. DB outages show up as not-ready, not as hung requests.
- **−** A 3 s `statement_timeout` also applies to Flyway migrations, so a long migration (index builds at P3+) has to `SET statement_timeout` itself.
- **−** Changing `AUTH_DB_PASSWORD` after first init doesn't update the role; that takes `ALTER ROLE` or a fresh volume.
- **−** Java's `Locale.ROOT` lowercasing and Postgres' `lower()` can disagree on rare characters (e.g. `İ`). The CHECK then rejects the insert instead of corrupting data. Bean Validation on input (P2.C2) narrows the accepted alphabet.
- **−** A gateway timeout doesn't cancel downstream work (ADR-023). The statement timeout bounds how long the DB keeps working on an abandoned request.
