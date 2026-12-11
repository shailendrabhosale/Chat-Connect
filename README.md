# ChatConnect

Real-time chat platform built as **Spring Boot 3 / Spring Cloud microservices**, designed like a production system from day one: every major decision has an ADR, every merge passes a CI gate, and message ordering is guaranteed by the database, not by hope.

[![ci](https://github.com/shailendrabhosale/Chat-Connect/actions/workflows/ci.yml/badge.svg)](https://github.com/shailendrabhosale/Chat-Connect/actions/workflows/ci.yml)
![Java 17](https://img.shields.io/badge/Java-17-orange) ![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-green) ![status](https://img.shields.io/badge/status-pre--V1%2C%20active-blue)

> **Status:** pre-V1, under active development. Auth, gateway and the chat schema are done; conversations and real-time delivery are next. See [Roadmap](#roadmap).

## Architecture (V1)

```mermaid
flowchart LR
  B[Browser SPA] -->|HTTPS /api, WSS /ws| GW[gateway :8080<br/>routing, JWT check, timeouts]
  GW -->|/api/auth/**| AU[auth-service :8081]
  GW -->|/api/chat/**| CH[chat-service :8082]
  AU --> ADB[(PostgreSQL authdb)]
  CH --> CDB[(PostgreSQL chatdb)]
  GW -.->|JWKS| AU
  CH -.->|JWKS| AU
```

Full design, including the V5 target (Kafka outbox, gRPC, realtime nodes on Redis, Elasticsearch): [docs/architecture.md](docs/architecture.md)

## What's interesting here

| Problem | How it's solved | Decision |
|---|---|---|
| Stateless auth across services | RS256 access JWTs, public keys served over JWKS, verified at the gateway **and** in each service | [ADR-005](docs/adr/005-jwt-access-tokens-rs256-jwks.md) |
| Session theft / replay | Rotating refresh tokens in HttpOnly cookies, stored only as SHA-256; a replayed token gets 401, and 10 concurrent refreshes of one token yield exactly one winner | [ADR-006](docs/adr/006-refresh-tokens-rotation-cookie.md) |
| Credential stuffing | Login throttling, RFC 7807 Problem Details errors | [ADR-026](docs/adr/026-credentials-login-throttle-problem-details.md) |
| Message ordering + no duplicates | Per-conversation gapless `seq` enforced by DB triggers; `(conversation, sender, client_msg_id)` unique for idempotent retries; UUIDv7 ids | [ADR-008](docs/adr/008-message-identity-and-seq-semantics.md) |
| Service isolation | Database-per-service (own role + schema) on one PostgreSQL server, Flyway migrations | [ADR-007](docs/adr/007-database-per-service-one-server.md) |
| Debuggability | One trace id across every hop, returned as `X-Trace-Id` | [ADR-003](docs/adr/003-observability-baseline-trace-correlation.md) |
| Safe merges | CI builds only changed modules, runs gitleaks, and one `required` job gates `main` | [ADR-024](docs/adr/024-ci-pipeline-and-merge-gate.md) |

All 13 decisions: [docs/adr](docs/adr)

## Tech stack

Java 17 · Spring Boot 3.5 · Spring Cloud Gateway (WebFlux) · Spring Security OAuth2 Resource Server · Spring JDBC · PostgreSQL 16 · Flyway · Micrometer Tracing (OTel) · JUnit 5 · Testcontainers · Docker (non-root, read-only FS, layered jars) · Docker Compose · GitHub Actions · gitleaks

## Run it locally

Needs JDK 17, Docker (with Compose v2) and `openssl`. Tested on Ubuntu 24.04 under WSL2.

```bash
git clone https://github.com/shailendrabhosale/Chat-Connect.git && cd Chat-Connect
./mvnw -B verify                    # build + all tests (Testcontainers needs Docker running)
deploy/compose/smoke-core.sh        # generates local secrets, starts the stack, runs smoke checks
```

Try it:
```bash
curl -s -X POST localhost:8080/api/auth/v1/register -H 'Content-Type: application/json' \
  -d '{"email":"demo@example.com","password":"a-long-demo-password"}'
```

## API (V1 so far)

| Method | Path | Auth |
|---|---|---|
| POST | `/api/auth/v1/register` | public |
| POST | `/api/auth/v1/login` | public, returns access JWT + refresh cookie |
| POST / DELETE | `/api/auth/v1/refresh` | refresh cookie |
| GET | `/api/auth/v1/jwks.json` | public |
| GET | `/api/chat/v1/me` | JWT |
| GET | `/api/auth/v1/admin/stats` | JWT, role ADMIN |

## Testing

185 tests across modules, including Testcontainers integration tests against real PostgreSQL (for example `ChatSchemaIT` proves the ordering invariants with mutation checks).

## Roadmap

- [x] P1 Walking skeleton: gateway, auth, chat, Compose, CI
- [x] P2 Auth: register/login, JWT + JWKS, refresh rotation, throttling, RBAC
- [x] P3.C1 Chat schema with DB-enforced ordering
- [ ] P3 Direct + group conversations, membership authorization
- [ ] Real-time delivery over WebSockets, React + Vite + TS client
- [ ] Kafka outbox, gRPC between services, Redis presence
- [ ] Elasticsearch search, Prometheus/Grafana/Jaeger, Kubernetes

## Author

**Shailendra Bhosale** · [GitHub](https://github.com/shailendrabhosale)
