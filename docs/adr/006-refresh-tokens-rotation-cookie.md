# ADR-006: Refresh tokens: opaque, hashed, single-use rotation, hardened cookie

- **Status:** Accepted · 2026-12-07 · P2.C4
- **Resolves (MP §7):** Refresh rotation in V4 vs the V1 security bullet → basic rotation now (P2); family reuse detection at P21.

## Context
Access tokens live 15 min (ADR-005). The SPA keeps them only in memory (architecture §6.4), so it needs a way to get new ones that JavaScript can't steal, that a stolen copy can't keep using quietly, and that logout ends.

## Options
- **Long-lived access tokens:** can't be revoked. Rejected.
- **JWT refresh tokens:** they'd need a denylist anyway to be revocable, so they offer nothing over opaque tokens. Rejected.
- **Opaque random tokens, stored hashed, single use, rotated, in an HttpOnly cookie** (chosen).
- **Where single use is enforced:** in app code (check, then update: a race window) vs **one atomic SQL UPDATE** (chosen).

## Decision
- **Token:** 32 bytes from `SecureRandom`, base64url (43 chars). The DB stores only **SHA-256**, as `bytea` with a CHECK that it's 32 bytes and UNIQUE, so a DB leak yields no usable tokens. Anything not 43 chars or not decoding to 32 bytes is rejected without a DB query.
- **Table `refresh_tokens`** (V3): `user_id` (FK, ON DELETE CASCADE), `family_id`, `token_hash`, `created_at`, `expires_at`, `used_at`, `revoked_at`. A **family** is one login session.
- **TTL** is 7 days per token (`auth.refresh.ttl`), computed on the **DB clock** (`now() + ttl`), and each refresh slides it. A cap on a family's total lifetime comes at P21.
- **Rotation is single use by construction:**
  ```sql
  UPDATE refresh_tokens SET used_at = now()
   WHERE token_hash = :hash AND used_at IS NULL AND revoked_at IS NULL AND expires_at > now()
  RETURNING user_id, family_id
  ```
  then the successor is inserted in the same family, in one transaction. A concurrent second UPDATE waits on the row lock, re-checks the WHERE clause under READ COMMITTED, and matches nothing.
- **Endpoints:**
  - login also sets the cookie;
  - `POST /api/auth/v1/refresh` → 200 with a new access token and a rotated cookie (`no-store`);
  - `DELETE /api/auth/v1/refresh` (logout) → revokes the **whole family**, clears the cookie, and returns 204 (idempotent; no cookie is fine).
  - Every unusable token (missing, malformed, unknown, used, revoked, expired) gets the same **401 `invalid-refresh-token`**.
- **Cookie:** `refresh_token`, `HttpOnly; Secure; SameSite=Strict; Path=/api/auth/v1/refresh; Max-Age=604800`.
  - JavaScript can't read it.
  - It's never sent cross-site, which is the CSRF baseline; CSRF tokens on cookie endpoints come at P21.
  - It travels only to the two endpoints above.
  - Browsers accept `Secure` on `localhost`, and Caddy terminates TLS in prod.

## Evidence (2026-12-07)
| Check | Result |
|---|---|
| `RefreshTokenIT` (7) | cookie attributes; the DB holds the SHA-256, never the raw token; rotation returns a new token and the successor works; **replay → 401** (AT); missing / garbage / well-formed-unknown / expired → the same 401; logout → 204, cookie cleared, revoked, idempotent; logout leaves the user's other sessions alone; **10 concurrent refreshes of one token → exactly 1 × 200 and 9 × 401** |
| mutation: drop `used_at IS NULL` | the replay and race tests fail (they guard the property) |
| compose, through the gateway | rotate 200, replay 401, logout 204, refresh after logout 401 |
| full build | 138 tests, 0 failures |

## Consequences
- **+** A stolen refresh token is single use, and the legitimate client's next refresh fails visibly. Logout is real.
- **−** Without reuse detection (P21), a thief who refreshes **first** keeps the session while the victim gets a 401. P21 turns "a used token was presented" into "revoke the family".
- **−** Used and expired rows accumulate, so a purge job is needed (DEBT-13).
- **−** Cookie endpoints rely on SameSite=Strict until P21's CSRF tokens. A cross-origin SPA (not planned; Caddy serves the same origin) would need SameSite and CORS revisited.
