# ADR-026: Credentials, login throttle, RFC 7807 in services

- **Status:** Accepted · 2026-12-07 · P2.C2
- **Numbering:** MP §7 assigns no ADR to P2.C2; 026 is the next free number.
- **Closes:** DEBT-5 (client IP from `X-Forwarded-For`), DEBT-9 (RFC 7807 in the services).

## Context
P2.C2 adds register/login (AT: 201/400/401/409/429). Passwords need storage with an upgrade path, the 401s must not reveal which emails exist, and brute force needs a brake. Behind the gateway, the TCP peer is the gateway, so any IP-keyed logic has to read `X-Forwarded-For` without trusting what the client put there. The MP's error format (RFC 7807) was only in place at the gateway.

## Options
- **Hashing:** BCrypt(12) via `DelegatingPasswordEncoder` (MP) vs Argon2 now. BCrypt is the MP choice; the `{id}` prefix gives a migration path without a schema change.
- **Throttle store:** in-memory per replica (chosen, while there's 1 replica until P7) vs Redis (arrives at P10/P15).
- **Client IP:** left-most `X-Forwarded-For` entry (spoofable; rejected) vs **N-th from the right, N = trusted proxy hops** (chosen).

## Decision
- **Hashing:** `DelegatingPasswordEncoder` with default `bcrypt` (cost 12), stored as `{bcrypt}$2a$12$…`; the schema `CHECK`s the `{id}` prefix (V2). Only `spring-security-crypto` is used; full Spring Security comes at P2.C5.
- **Register:** `email` must be `@Email`, ≤ 254 characters, with no surrounding whitespace (strict, not silently trimmed). `password` must be **12 characters to 72 UTF-8 bytes**, because BCrypt only uses 72 bytes and Spring 6.3+ rejects longer input. Responses:
  - **201** with `Location` and `{id, email}`;
  - **409 `email-taken`**, matched ignoring case. This reveals that an email exists; it's accepted because the MP AT requires 409, and the IP throttle limits enumeration.
- **Login:** only bounds checks; policy isn't re-validated, so a later policy change can't lock out old passwords.
  - **200** with `{id, email}` (tokens arrive at P2.C3).
  - **401 `invalid-credentials`**, with **an identical body and comparable timing** for an unknown email and a wrong password: an unknown email is checked against a dummy BCrypt hash. Inputs over 72 bytes are an ordinary 401.
- **Throttle** (`auth.login-throttle.*`, fixed windows):
  - **per client IP:** 20 requests/min across register and login. It runs before BCrypt, so it also protects CPU.
  - **per email:** 5 failed logins per 15 min, then **429** (even with the right password, from any IP) until the window ends. A success resets it.
  - Every 429 carries **`Retry-After`**.
  - Expired windows are swept every 1024 operations, so memory stays bounded.
- **Client IP** (`auth.trusted-proxy-hops`, default 1 = the gateway): the entry that many positions from the right of `X-Forwarded-For`. Anything further left came from the client and is ignored. With no header (direct/IDE calls) the socket address is used. Set it to 2 once Caddy fronts the gateway (P6).
- **RFC 7807 in auth- and chat-service:**
  - a `ResponseEntityExceptionHandler` advice gives every error `type = urn:chatconnect:problem:<slug>`, `title`, `status`, `instance` and `traceId` (from the MDC, so web-slice tests need no Tracer);
  - validation errors list `{field, message}`, never the rejected value;
  - unexpected exceptions become 500 `internal-error` with one ERROR log line.

  chat has a copy of the generic part (ADR-001; a third MVC copy triggers a starter ADR).

## Evidence (2026-12-07)
| Check | Result |
|---|---|
| `AuthApiIT` (12) | 201 + Location + `{bcrypt}$2a$12$` hash; 400 ×4 (invalid email, blank email, short password, 74-byte password; field named, value never echoed) + malformed JSON 400; 409 ignoring case; 200; 401 bodies identical, with the unknown-email path taking more than half the wrong-password time; 5 failures → 429 + `Retry-After`, also from another IP; IP limit → 429, and a spoofed left-most XFF doesn't help |
| unit | `LoginThrottleTest` 4 (windows, retry-after, reset, sweep); `ClientIpResolverTest` 4 (1/2 hops, no header, too few entries) |
| 404 in auth and chat | `application/problem+json`, `not-found`, `traceId` = `X-Trace-Id` |
| compose, through the gateway | V2 applied; register 201, duplicate 409, login 200, wrong/unknown 401; 21st request from one client → 429, `Retry-After: 49`, full problem body |
| full build | 113 tests, 0 failures |

## Consequences
- **+** No account oracle in login, brute force is bounded per account and per client, and every service error looks the same.
- **−** Throttle state is per replica and lost on restart. P7's second replica doubles the effective limits until Redis (P15).
- **−** An attacker can deliberately exhaust a victim's 5 failures, giving a temporary lockout (15 min), not a permanent one. Revisit with CAPTCHA/step-up if it becomes a problem.
- **−** `trusted-proxy-hops` must match the deployment. Too low, and clients can spoof their IP; too high, and every user behind a proxy shares one bucket. Calls that reach auth directly, bypassing the gateway, can choose their XFF, which is why auth is never published in prod.
- **−** BCrypt(12) costs ~250 ms CPU per register/login, and the IP throttle is what keeps that from becoming a DoS lever.
