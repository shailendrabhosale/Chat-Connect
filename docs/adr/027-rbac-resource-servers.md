# ADR-027: RBAC and JWT validation at every hop

- **Status:** Accepted · 2026-12-07 · P2.C5 · amended 2026-12-07 (P2.C5-fix, see the end)
- **Numbering:** MP §7 assigns no ADR to P2.C5; 027 is the next free number. This implements ADR-005's zero-trust decision (I13).

## Context
P2.C5's AT is: no token 401, USER 403, ADMIN 200. I13 makes the gateway the **first** filter, not the only one: every service re-validates and authorises its own resources. Verifiers need a shared, strict recipe, and their JWKS fetch is a remote call like any other (I14).

## Options
- **Gateway-only validation, with services trusting forwarded identity headers:** an internal caller can bypass the gateway or spoof the headers (confused deputy). Rejected.
- **Every hop validates the JWT via JWKS (chosen),** with authorization at the owning service.
- **Roles:** a constant `[USER]` in the token (P2.C3) vs **persisted** roles (chosen: `users.roles text[]`).
- **Decoder setup:** Boot's `jwk-set-uri` / `issuer-uri` auto-config (no JWKS timeouts; `issuer-uri` attempts OIDC discovery and expects a URL issuer) vs **explicit decoder beans** (chosen).

## Decision
- **Roles:** V4 adds `users.roles text[] NOT NULL DEFAULT '{USER}'` with `CHECK (roles <@ {USER,ADMIN} AND cardinality >= 1)`, and the token's `roles` claim is read from the DB at login/refresh. ADMIN is granted by SQL; there's no grant API yet. A role change applies to **new tokens only**, within the 15-min TTL (tested).
- **One verification recipe** (auth, chat, gateway): RS256 only, `JwtValidators.createDefaultWithIssuer("chatconnect-auth")` (exp/nbf, 60 s skew) plus an `aud ∋ chatconnect` validator; `roles` → `ROLE_*`.
  - **auth** verifies with its own public key (no self-call).
  - **chat** and the **gateway** use JWKS (`AUTH_JWKS_URI`; on the compose network `http://auth-service:8081/...`) with **connect 1 s / read 2 s** timeouts.
  - Measured: JWKS is **not** fetched per request (0 fetches across 5 requests after warm-up).
- **What's public:** at the gateway `POST register/login`, `refresh` (cookie, ADR-006), `GET jwks.json` and the pings; at each service, its own subset. Every other `/api/**` is authenticated. Non-API paths fall through (only health is exposed, everything else 404). Matchers are **method-aware**: `DELETE /api/chat/v1/ping` gets 401.
- **Authorization at the owner:** `@EnableMethodSecurity`, `GET /api/auth/v1/admin/stats` with `@PreAuthorize("hasRole('ADMIN')")`. The gateway only authenticates.
- **Errors as RFC 7807 with traceId:**
  - 401 `unauthorized` with `WWW-Authenticate: Bearer` (and `error="invalid_token"` when a token was sent; never why);
  - 403 `forbidden`, both from the filter chain and from `@PreAuthorize` inside MVC (without that, they hit the catch-all and became 500);
  - **503 `auth-unavailable` + `Retry-After: 5`** when JWKS is unreachable: not 401 (the token may be fine) and not 500 (not our bug).

  On the gateway, the reactive decoder surfaces a failed fetch as a raw `WebClientRequestException`; it's wrapped as a `JwtException` so it takes the same 503 path.
- **Stateless:** no session, no saved request, CSRF off (bearer APIs; the refresh cookie relies on SameSite=Strict until P21). `SecurityConfig` is servlet-only (`@ConditionalOnWebApplication`), so non-web test contexts don't need `HttpSecurity`.

## Evidence (2026-12-07)
| Check | Result |
|---|---|
| auth `SecurityIT` (6) | **no token 401 + `Bearer`; USER 403; ADMIN 200** (AT); roles come from the DB; an old token keeps its old roles; tampered token 401 `invalid_token`; public endpoints open; non-API 404 |
| chat `ChatSecurityTest` (5) + `ChatAuthUnavailableTest` (1) | no token 401; valid → `/me` returns sub + roles; wrong aud / wrong iss / expired / foreign key with our kid / garbage → 401 `invalid_token`; JWKS cached; JWKS down → 503 in 0.25 s. Mutation: without the failure handler it's **500** |
| gateway `GatewaySecurityTest` (5) + `GatewayAuthUnavailableTest` (1) | no token or invalid token → 401 and the upstream is **never called**; a valid token is forwarded unchanged; public routes pass; method-aware matchers; JWKS down → 503 + `Retry-After` |
| compose, through the gateway | no token 401; USER: chat `/me` 200, admin 403; ADMIN 200; tampered 401 |
| full build | 157 tests, 0 failures |

## Consequences
- **+** A request is checked by the gateway **and** the owning service, so an internal caller that skips the gateway still meets validation. Auth outages degrade to a clear 503.
- **−** A revoked or downgraded user keeps their old token's roles until `exp` (≤ 15 min). The jti denylist comes at P21.
- **−** A JWKS cache plus key rotation means a new `kid` must be published before signing with it (P21 overlapping keys). Nimbus re-fetches on an unknown kid.
- **−** Duplication has passed the rule of three (ADR-001): the verification recipe now exists 3× (auth, chat, gateway) and the RFC 7807 advice/handlers 2× MVC + 1× reactive. A `shared/platform-web` starter needs an ADR when the 4th service arrives (DEBT-14, P9).

## Amendment 2026-12-07 (P2.C5-fix, from REVIEW P2)
Each finding was reproduced against the running stack, then fixed test-first:

| Finding (reproduced) | Fix | Proof |
|---|---|---|
| A stale `Authorization` header made **public** endpoints 401: refresh with a valid cookie → 401 at the gateway and at auth. `permitAll` skips authorization only; the bearer filter still decodes any header. P5's interceptor would break refresh and login | one `PUBLIC` matcher per service, used **both** for `permitAll` and by a bearer resolver/converter that returns nothing for public requests | auth `SecurityIT`: login 200 / refresh 200 / register 201 / ping 200 with a stale header, protected endpoint still 401; gateway: the requests reach upstream; chat: ping 200; smoke: login with a stale header 200 |
| **JWKS amplification:** 10 unauthenticated requests with random `kid`s → 11 fetches on auth. Spring's sources refetch on every unknown kid | `CooldownJwkSource` (chat + gateway): cached set (TTL 5 min); an unknown kid refetches at most once per **30 s**, otherwise "no key" → 401; refresh attempts are cooled down while a cache exists; **stale-if-error ≤ 1 h**; no usable set → `KeySourceException` → **503** (an auth outage never looks like bad tokens). The JWKS fetch is bounded: 1 s connect / 2 s read / 50 KiB | `CooldownJwkSourceTest` (7): a flood of 100 unknown kids costs 1 fetch, rotation is picked up after the cooldown, TTL refresh, an outage serves stale and isn't retried per request, stale expires, no cache → error. Integration: 20 random kids → ≤ 1 fetch (chat, gateway). **Mutation:** Spring's stock source → 20 fetches |
| A signed token **without `exp`** was accepted (200): the timestamp validator checks exp only when present | `JwtClaimValidator<Instant>(exp, nonNull)` in the shared recipe (auth, chat, gateway) | no-exp token → 401 in auth, chat, gateway |
| `AUTH_JWKS_URI` hardcoded in compose, breaking the IntelliJ workflow for auth (every token check → 503) | `${AUTH_JWKS_URI:-…}` plus the header recipe (`AUTH_SERVICE_URI` + `AUTH_JWKS_URI` → WSL IP) | auth run on the host: register 201, chat `/me` via the gateway 200, and the host JVM served both verifiers' JWKS fetches |

Folded in: the smoke "tamper" was a no-op 1 time in 64 (it now flips the character deterministically); the smoke used a fixed password published in the repo and left ADMIN accounts behind (it now uses a random password per run and deletes its user); Postgres `DETAIL` lines logged emails (`log_error_verbosity=terse`: 0 `DETAIL` lines on a 409). gitleaks' `curl-auth-header` rule flagged the deliberately fake header in the smoke script; it carries an explicit `gitleaks:allow` with the reason.

Servlet note: Spring Security 6.5's `NimbusJwtDecoder` has no `withJwkSource`, so chat builds a `DefaultJWTProcessor` (RS256 key selector over the cooldown source, Nimbus claim checks off) and passes it to `new NimbusJwtDecoder(processor)`. Spring's validators remain the single source of truth for claims.

