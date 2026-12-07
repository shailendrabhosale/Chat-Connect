# ADR-027: RBAC and JWT validation at every hop

- **Status:** Accepted · 2026-12-07 · P2.C5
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
