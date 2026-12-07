# PROJECT_STATE (the only memory, MP §5)

**Last done:** P3.C1 · 2026-12-07 (IRREVERSIBLE gate **approved**: ADR-007/008, G1–G5): `chatdb` (role `chat`) via idempotent `db-init` bootstrap; V1 conversations(last_seq, fillfactor 80) / members(role, last_read_seq) / messages(PK (conversation_id, seq), UNIQUE (conversation_id, sender_id, client_msg_id), body 1–4096 bytes, UUIDv7 checks); **I2 enforced by triggers** (+1 step, deferred gapless check, seq from counter, immutable identity, no delete). AT: `ChatSchemaIT` 13/13 (mutation-checked), compose: chatdb V1 + I7 isolation; full build 185 tests
**Next:** `GO P3.C2` (direct (canonical pair unique) + group conversations; member add/remove via auth lookup (500 ms); membership authz: non-member → 404; duplicate direct → same id). Pending from you: `ANS` to the P1 and P2 interview questions. Merge flow: branch → PR → green `required` → `gh pr merge <n> --squash`
**Version / tag:** pre-V1 · `p1-done`, `p2-done`

## Stack pins (I16; recorded in ADR-002)
| Item | Pin | Note |
|---|---|---|
| Java | 17 | local: Ubuntu OpenJDK 17.0.21 (WSL); images: `eclipse-temurin:17` (same OpenJDK 17 line) |
| Spring Boot | 3.5.16 | last OSS 3.5.x release; future work stays on 3.x |
| Spring Cloud | 2025.0.3 | final OSS 2025.0.x train; verified at P1.C1: contexts start on Boot 3.5.16 |
| Gateway starter | `spring-cloud-starter-gateway-server-webflux` (4.3.5) | not the legacy `spring-cloud-starter-gateway` |
| Maven | 3.9.16 via `./mvnw` | script-only wrapper, `distributionSha256Sum` pinned to the `.zip` |

## P0 environment (verified 2026-11-27 from this machine)
| Item | State | Status |
|---|---|---|
| Host | Windows 11, 15.8 GB RAM, 16 logical CPUs; C: 16.6 GB free, D: 77.1 GB free | ok |
| WSL | 2.6.3, Ubuntu 24.04.3 (default distro), systemd on; `.wslconfig` memory=10GB, swap=4GB → 9,944 MiB RAM + 4,096 MiB swap | done |
| JDKs in WSL | Ubuntu OpenJDK 8, 17.0.21, 21.0.13; `java`/`javac` alternatives manual → **17** (they were switched to 21 between 11-27 and 12-05, which made `./mvnw` fail the enforcer; restored 2026-12-07). `~/.bashrc` derives `JAVA_HOME` from `javac` (the line appears 3×, lines 119-121) | done |
| JDKs on Windows | Temurin 17.0.16, 21.0.8; Windows `JAVA_HOME` = 21 | not used (D4 = WSL) |
| Docker | Docker Desktop engine 29.9.3; WSL integration for Ubuntu on (`/var/run/docker.sock` present); its disk image is no longer under `%LOCALAPPDATA%\Docker\wsl\disk` (moved; new location not checked) | done |
| Ubuntu disk | still on C: (`%LOCALAPPDATA%\wsl\{03fdfa68…}`) | optional: `wsl --shutdown`, then `wsl --manage Ubuntu --move D:\WSL\Ubuntu` |
| Maven | system 3.8.7 in WSL; project uses `./mvnw` → 3.9.16 | ok |
| `unzip` in WSL | installed 2026-11-27; `./mvnw` downloads + checksum-verifies Maven 3.9.16 from a clean cache | done |
| Node | absent | needed by P5 |
| Working folder | **`~/code/chatconnect`** (WSL), branch `main`, synced to `9d132b7`; git `filemode=true`, `ignorecase=false`, `autocrlf=input`; no remote yet (GitHub at P1.C5) | done |
| Previous folder | `D:\SHAILU\Projects\chatconnect`: holds `9d132b7` only and won't receive further work | yours to archive or delete |
| Claude Code CLI in WSL | installed | done |
| GitHub | remote `origin` = `https://github.com/shailendrabhosale/Chat-Connect` (public). `gh` 2.45.0 signed in with a classic token (scopes `repo`, `workflow`, `read:org`, `gist`; 30 days → **renew ~2026-12-27**). `gh auth setup-git` is the git credential helper. Device login (`--web`) fails with `slow_down` on this gh version | done |
| IntelliJ | — | open `\\wsl.localhost\Ubuntu\home\algosatan\code\chatconnect` with the WSL JDK 17 as project SDK |
| Docker Desktop ports | published ports are bound on **Windows**, so a port free in WSL can still be busy (18080 was, PID 18008). Check both sides: `ss -tln` and `netstat.exe -ano`. Containers reach a WSL-run JVM only via the WSL eth0 IP, not via `host.docker.internal` (ADR-004) | known |
| Shell | `~/.bashrc` line 119 `cd /mnt/d/shailu/prog_practices/java/` | note: new WSL terminals start on /mnt/d, so `cd ~/code/chatconnect` first |

**P0 AT (in WSL), 2026-11-27:** `java`/`javac` 17.0.21 ✓ · `docker info` → 29.9.3 Docker Desktop ✓ · 9,944 MiB RAM ✓ · branch `main` ✓

## Open decisions
- ~~D1: Spring Boot line~~ **Decided 2026-11-27: Boot 3.5.16, stay on 3.x** (your call: stability). The risk is tracked as DEBT-1.
- ~~D2: Docker runtime~~ **Decided 2026-11-27: Docker Desktop's engine** (already installed). It stands in for MP §0's "Docker Engine inside WSL2". Trade-offs: Desktop's Windows-side processes use some RAM, and the prod VM (P6) will run plain Docker Engine, so compose files must not rely on Desktop-only features such as `host.docker.internal`.
- **D3: CLAUDE.md size.** It's 35 KB / 5,579 words, loaded every turn. Splitting it needs an ADR; see the agent playbook.
- ~~D4: where builds run~~ **Decided 2026-11-27: WSL, working folder `~/code/chatconnect`**, which matches MP §0. Files, JDK, Maven, git, Docker socket and the Claude Code CLI all stay on the WSL side. Avoid building from `/mnt/d` or editing through `\\wsl.localhost` with Windows tools, since cross-boundary file IO is slow. IntelliJ's WSL support is the exception.
- ~~D5: cost and repo visibility~~ **Decided 2026-11-27: zero cost.** The GitHub repo is **public**: free hosted Actions runners and free branch protection (a private repo on GitHub Free spends paid minutes, $12/month included). Free tiers only from here on, including the P6 VM. Before the first push, gitleaks v8.30.1 scanned all history (8 commits) and the working tree: no leaks. Published with the repo: commit email `shailu.codes@gmail.com` and local paths in docs.

## Services
| Name | Module | Port | DB | Replicas | State |
|---|---|---|---|---|---|
| gateway | `services/gateway` (Spring Cloud Gateway, WebFlux) | 8080 | — | 1 | routes `/api/auth/**`, `/api/chat/**`; JWT required on `/api/**` except public (ADR-027); timeouts + RFC 7807 edge errors (ADR-023); image `chatconnect/gateway` |
| auth-service | `services/auth-service` (Spring MVC) | 8081 | PG `authdb` (role `auth`) | 1 | `POST /api/auth/v1/register`, `/login` (→ access JWT + refresh cookie), `POST`/`DELETE /api/auth/v1/refresh`; `GET /api/auth/v1/jwks.json`, `/ping`, `/admin/stats` (ADMIN); image `chatconnect/auth-service` |
| chat-service | `services/chat-service` (Spring MVC) | 8082 | PG `chatdb` (role `chat`) | 1 | `GET /api/chat/v1/ping`, `/me` (JWT); image `chatconnect/chat-service` |

Endpoints on every service: `/actuator/health/liveness`, `/actuator/health/readiness` (only `health` exposed). Every response carries `X-Trace-Id`.
Package root `dev.chatconnect.*`; groupId `dev.chatconnect`; version `0.1.0-SNAPSHOT`.

## Topics
none (P8).

## Schema versions
| Service | DB | Version | Migration | Since |
|---|---|---|---|---|
| auth-service | authdb | V1 | `V1__users.sql`: users(id uuidv7, email lowercase unique, created_at) | P2.C1 |
| auth-service | authdb | V2 | `V2__users_password_hash.sql`: password_hash NOT NULL, `{id}` prefix CHECK | P2.C2 |
| auth-service | authdb | V3 | `V3__refresh_tokens.sql`: refresh_tokens(user FK cascade, family_id, sha256 bytea unique, expires/used/revoked) | P2.C4 |
| auth-service | authdb | V4 | `V4__users_roles.sql`: roles text[] default {USER}, CHECK ⊆ {USER,ADMIN} | P2.C5 |
| chat-service | chatdb | V1 | `V1__conversations_members_messages.sql`: conversations/members/messages + I2 triggers (ADR-008) | P3.C1 |

## Env vars
| Name | Service | Secret? | Where set |
|---|---|---|---|
| SERVER_PORT | all | no | optional override; defaults 8080/8081/8082 in `application.yml` |
| APP_ENV | all | no | ECS `service.environment`; default `local` |
| TRACING_SAMPLING_PROBABILITY | all | no | default `1.0`; prod 0.1 at P20 (trace IDs are logged even when unsampled) |
| HOSTNAME | all (read) | no | ECS `service.node.name`; set by Docker/K8s; default `local` |
| AUTH_SERVICE_URI | gateway | no | route target; default `http://localhost:8081`; compose default `http://auth-service:8081` |
| CHAT_SERVICE_URI | gateway | no | route target; default `http://localhost:8082`; compose default `http://chat-service:8082`, overridden to the WSL IP in the IDE workflow |
| GIT_SHA, APP_VERSION | compose build args | no | OCI `revision`/`version` labels; default `dev` (the smoke script sets GIT_SHA) |
| IMAGE_TAG | compose | no | image tag; default `dev` (GHCR + sha tags at P6.C2) |
| AUTH_DB_URL | auth-service | no | default `jdbc:postgresql://localhost:15432/authdb` (IDE → compose PG); compose sets `postgres:5432` |
| AUTH_DB_USER | auth-service | no | default `auth` |
| AUTH_JWT_PRIVATE_KEY_FILE | auth-service | **yes (file)** | path to PKCS#8 PEM; compose mounts `deploy/compose/secrets/jwt-signing.pem` (gitignored, generated by `smoke-core.sh`) at `/run/secrets/jwt-signing.pem`; IDE: point at that file |
| AUTH_JWKS_URI | gateway, chat-service | no | default `http://localhost:8081/api/auth/v1/jwks.json`; compose `${AUTH_JWKS_URI:-http://auth-service:8081/...}` (IDE workflow: the WSL IP) |
| CHAT_DB_URL | chat-service | no | default `jdbc:postgresql://localhost:15432/chatdb`; compose `postgres:5432` |
| CHAT_DB_USER | chat-service | no | default `chat` |
| CHAT_DB_PASSWORD | chat-service, db-init | **yes** | `deploy/compose/.env` (appended by `smoke-core.sh` if missing) |
| AUTH_TRUSTED_PROXY_HOPS | auth-service | no | default 1 (gateway); set 2 once Caddy fronts the gateway (P6) |
| AUTH_DB_PASSWORD | auth-service, postgres init | **yes** | `deploy/compose/.env` (gitignored, 600; generated by `smoke-core.sh`); IDE run: export it from that file |
| POSTGRES_PASSWORD | postgres | **yes** | `deploy/compose/.env` (as above) |

## Compose profiles
| Profile | Services | Since | Run |
|---|---|---|---|
| core | gateway, auth-service, chat-service, postgres (volume `pgdata`), db-init (one-shot bootstrap) | P1.C4 / P2.C1 / P3.C1 | `cd deploy/compose && docker compose --profile core up -d --build --wait`; full AT: `deploy/compose/smoke-core.sh` |

Rule (ADR-004): core + at most 2 heavy profiles at once. IDE workflow: stop the service's container first, then point the gateway at `http://$(hostname -I | awk '{print $1}'):<port>`.

## Measurements
| Metric | Value | Command | Env | Date |
|---|---|---|---|---|
| gateway hung-connect → 503 | ~1.03 s (warm), one attempt | `GatewayConnectTimeoutTest` (`@RepeatedTest(3)` probe) | WSL2, local jars | 2026-11-27 |
| gateway slow-upstream → 504 | 5.003–5.045 s gateway-side | 3 × `curl :8090/api/chat/v1/ping` against a 7 s stub; ECS `event.duration` + monotonic wrapper | WSL2, local jars | 2026-11-27 |

| core profile idle memory | gateway 176–190 MiB, auth 123–150 MiB, chat 128–130 MiB (limits 3 × 512 MiB) | `docker stats --no-stream` in `smoke-core.sh` | Docker Desktop 29.9.3, WSL2, 2 runs | 2026-11-27 |
| core profile up → all healthy | 12.6 s (images cached); 28.5 s incl. image rebuilds with a warm Maven cache | `smoke-core.sh` (`up --build --wait`) | same | 2026-11-27 |
| gateway image cold build | 54 s | `docker build -f services/gateway/Dockerfile .` (empty Maven cache) | same | 2026-11-27 |
| container SIGTERM stop | 0.3–0.5 s, exit 143 (shell-form ENTRYPOINT: 5.3 s, exit 137, no drain) | `smoke-core.sh`; `docker stop -t 5` probe | same | 2026-11-27 |

| CI first full run (PR #1) | builds 35–47 s (3 modules in parallel), gitleaks 11 s, `changes` 3 s; 72 tests, 0 skipped | GitHub Actions, ubuntu-24.04 | GitHub-hosted runner | 2026-11-27 |

| image rebuild after a new GIT_SHA | all 6 runtime steps cached (before P1.C4-fix: all re-ran, incl. the 24.7 MB dependencies layer) | `docker build --progress=plain --build-arg GIT_SHA=<new>` ×2 | WSL2, Docker 29.10.1 | 2026-12-07 |

| postgres idle memory | 73 MiB (limit 256 MiB); core stack ≈ 0.6 GiB | `smoke-core.sh` | WSL2, Docker 29.10.1 | 2026-12-07 |
| auth readiness with PG stopped | 503 DOWN in 1.03 s (pool acquire budget), liveness UP | `docker compose stop postgres` + curl, monotonic wrapper | same | 2026-12-07 |
| statement_timeout | `pg_sleep(10)` cut at 3.0 s | `UsersSchemaIT` | Testcontainers postgres:16-alpine | 2026-12-07 |

**Measurement rule (I15):** on this host, curl 8.5.0's `time_total` under-reports by 0.2–0.4 s (4.62–4.80 s against 5.00 s server-side). Take timings from server-side durations or a monotonic wrapper, never from curl.

## Known debt
| ID | Item | Fix-by |
|---|---|---|
| ~~DEBT-2~~ | ~~I10 not in the shells~~: closed at P1.C2 | done |
| DEBT-3 | gateway `/actuator/health` reachable on the public port (details-free); Caddy must block `/actuator/*` | P6.C2 |
| ~~DEBT-5~~ | ~~(closed at P2.C2: client IP = N-th XFF entry from the right, ADR-026)~~ SCG appends the client's `X-Forwarded-For`; IP-keyed logic (login throttle, rate limits) must use the right-most trusted hop, never the left-most | P2.C2 |
| ~~DEBT-6~~ | ~~(closed at P2.C1: acquire 1 s + statement 3 s, ADR-025)~~ Deadline nesting: architecture §5.1 proposes PG `statement_timeout` 5 s + pool acquire 2 s behind a 5 s gateway timeout, which breaks §5.1's own rule. Set e.g. acquire 1 s, `statement_timeout` 3 s | P2.C1 |
| DEBT-7 | The gateway bounds only time-to-headers (5 s); a body stalling after headers is bounded by the client (browser 10 s). Decide Reactor Netty's read timeout together with the `/ws` timeout | P4.C1 |
| ~~DEBT-4~~ | ~~stop grace + exec-form ENTRYPOINT~~: closed at P1.C4 (30 s grace, exec form, exit 143 asserted by `smoke-core.sh`) | done |
| DEBT-8 | Container memory and transport are proven idle only: 75% heap + 64m direct (gateway) inside 512m, and NIO chosen over epoll (noexec `/tmp`). Validate under k6 (watch exit 137 / `OOMKilled`) and measure epoll vs NIO | P6.C3 |
| ~~DEBT-9~~ | ~~(closed at P2.C2: RFC 7807 advice in auth + chat, ADR-026)~~ auth-service and chat-service return Boot's default error JSON, not RFC 7807 (MP §0); the gateway passes it through. Enable problem details + the `urn:chatconnect:problem:<slug>` / `traceId` convention | P2.C2 |
| DEBT-10 | The gateway trusts a client-sent `traceparent`, so external callers pick the traceId (and later the sampled flag). Strip or re-root inbound trace headers at the edge before traceId becomes the log pivot | P19 |
| DEBT-11 | Login throttle is in memory per replica (lost on restart; P7's 2nd replica doubles effective limits) | P15 (Redis) |
| DEBT-12 | Local JWT dev key is 0644 (uid-10001 container must read the bind mount); real environments need service-user-only secrets | P21 |
| DEBT-13 | Used/expired/revoked `refresh_tokens` rows are never purged. Purge must keep used tokens for P21's reuse-detection window, so it's designed with it | P21 |
| DEBT-14 | Rule of three passed (ADR-001): JWT verification recipe ×3 (auth, chat, gateway), RFC 7807 advice/handlers ×2 MVC + 1 reactive. Extract a `shared/platform-web` starter by ADR | P9 (4th service) |
| NOTE-1 | `/login` changed its response shape inside `/v1` (P2.C2 → P2.C3) before any release. I9 (add fields only; breaking = new version) applies strictly from V1 (P6) | P6 |
| DEBT-1 | Spring Boot 3.5 / Spring Cloud 2025.0 have been past OSS support since 2026-06-30, so no upstream CVE patches. Mitigation: override managed dependency versions (e.g. Tomcat, Netty, Jackson, PG driver) in the parent BOM when a fix exists; Trivy exceptions (P21) only with a reason and an expiry date | ADR only (I16); Boot 4 stays in V6 |

## Open ADRs
- Accepted: ADR-001 (repo structure/build model), ADR-002 (stack pins, tool choices, D1, D2), ADR-003 (observability baseline, W3C trace-id correlation), ADR-004 (container images, local resource budget; amended 2026-12-07), ADR-007 (database per service on one server, `db-init`), ADR-008 (message identity + seq semantics, trigger-enforced), ADR-005 (JWT access tokens: RS256, JWKS, mounted key), ADR-006 (refresh tokens: hashed, single-use rotation, cookie), ADR-025 (persistence: PG per service, JdbcClient + Flyway), ADR-026 (credentials, login throttle, RFC 7807 in services), ADR-027 (RBAC, JWT validation at every hop), ADR-024 (CI pipeline, merge gate), ADR-023 (gateway routing, timeouts, edge errors; amended 2026-12-07; takes 023 because §7 reserves 001–021 and 022 is earmarked for D3).
- Proposed, not written: ADR-022, CLAUDE.md split (D3, agent playbook §5). Your call; it changes the frozen MP.
- ~~Pending: `.claude/settings.json` allowlist~~ **Done 2026-11-27:** committed with `./mvnw`, the non-destructive `docker compose` subcommands (up/ps/logs/config/build/stop) and read-only git (status/diff/log/show). `docker compose down` and `git branch` stay behind prompts (`down -v` deletes volumes, `branch -D` deletes branches). Gap: `docker compose --profile … <cmd>` doesn't match these prefixes, so it still prompts.
