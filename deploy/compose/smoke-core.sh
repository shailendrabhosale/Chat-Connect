#!/usr/bin/env bash
# P1.C4 acceptance check for the compose core profile (ADR-004). Leaves the stack running.
#   deploy/compose/smoke-core.sh
# Checks: build + all healthy, routing through the gateway with one traceId across hops,
# non-root + root-owned app files + read-only root FS + JSON-only logs, idle memory, graceful
# SIGTERM stop (DEBT-4). Log checks read only this run's lines: containers are reused across runs
# and keep earlier logs, so an old "Graceful shutdown complete" must not satisfy a new run.
# Timings use date, not curl's time_total (which under-reports on WSL2, see PROJECT_STATE).
set -euo pipefail
cd "$(dirname "$0")"
export GIT_SHA="${GIT_SHA:-$(git rev-parse --short HEAD 2>/dev/null || echo dev)}"

# Local secrets (I11): random values, gitignored, owner-only. Keys added by later checkpoints are
# appended to an existing .env; existing values are never changed.
( umask 077; touch .env )
for key in POSTGRES_PASSWORD AUTH_DB_PASSWORD CHAT_DB_PASSWORD; do
  if ! grep -q "^$key=" .env; then
    printf '%s=%s\n' "$key" "$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')" >> .env
    echo "== added $key to deploy/compose/.env (random, gitignored)"
  fi
done
# JWT signing key (ADR-005): RSA 3072, PKCS#8, gitignored (*.pem). 0644: the uid-10001 container
# must read it through the bind mount; local dev only.
if [[ ! -f secrets/jwt-signing.pem ]]; then
  mkdir -p secrets
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out secrets/jwt-signing.pem 2>/dev/null
  chmod 0644 secrets/jwt-signing.pem
  echo "== created deploy/compose/secrets/jwt-signing.pem (RSA 3072, gitignored)"
fi

compose() { docker compose --profile core "$@"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
now() { date +%s.%N; }
since() { printf '%.1f' "$(echo "$(now) - $1" | bc)"; }
# RFC 3339 with a 2 s margin, for docker's --since (same clock: WSL and Docker share one kernel).
stamp() { date -u -d '-2 seconds' +%Y-%m-%dT%H:%M:%S.%NZ; }
run_start=$(stamp)
logs() { compose logs --no-log-prefix --since "$run_start" "$@"; }
services=(gateway auth-service chat-service)

# The access line is written after the response is flushed, so poll briefly.
await_log() { # $1=service $2=pattern
  for _ in $(seq 1 40); do
    logs "$1" | grep -q "$2" && return 0
    sleep 0.25
  done
  return 1
}

echo "== build + start, waiting for healthy"
start=$(now)
# --force-recreate: a fresh stack every run, and no stale containers (Docker Desktop loses a
# container's bind-mount mirror across its restarts/updates: "docker-desktop-bind-mounts ... no such file").
compose up -d --build --force-recreate --wait --wait-timeout 180 >/dev/null || { compose ps; fail "stack did not become healthy"; }
echo "   all healthy after $(since "$start") s (includes image build)"
compose ps --format 'table {{.Service}}\t{{.Status}}\t{{.Ports}}' | sed 's/^/   /'

echo "== routing + trace propagation"
for svc in auth chat; do
  headers=$(curl -fsS -D - -o /dev/null "http://localhost:8080/api/$svc/v1/ping") \
    || fail "GET /api/$svc/v1/ping via the gateway"
  trace=$(printf '%s' "$headers" | tr -d '\r' | awk -F': ' 'tolower($1)=="x-trace-id" {print $2}')
  [[ $trace =~ ^[0-9a-f]{32}$ ]] || fail "no X-Trace-Id on /api/$svc/v1/ping"
  await_log gateway "\"traceId\":\"$trace\"" || fail "traceId $trace missing from gateway logs"
  await_log "$svc-service" "\"traceId\":\"$trace\"" || fail "traceId $trace missing from $svc-service logs"
  echo "   /api/$svc/v1/ping 200; traceId $trace in gateway + $svc-service logs"
done

echo "== database (P2.C1)"
v1=$(compose exec -T postgres psql -U postgres -d authdb -tAc \
  "SELECT version || ':' || success FROM flyway_schema_history WHERE version = '1'")
[[ $v1 == "1:true" ]] || fail "Flyway V1 not applied in authdb (got '$v1')"
ready=$(curl -fsS http://localhost:8081/actuator/health/readiness) || fail "auth-service readiness"
[[ $ready == '{"status":"UP"}' ]] || fail "auth-service readiness: $ready"
public_connect=$(compose exec -T postgres psql -U postgres -tAc \
  "SELECT has_database_privilege('public', 'authdb', 'CONNECT')")
[[ $public_connect == "f" ]] || fail "PUBLIC can connect to authdb (I7)"
echo "   authdb: Flyway V1 applied; auth readiness (incl. db) UP; PUBLIC can't connect"
c1=$(compose exec -T postgres psql -U postgres -d chatdb -tAc \
  "SELECT version || ':' || success FROM flyway_schema_history WHERE version = '1'")
[[ $c1 == "1:true" ]] || fail "Flyway V1 not applied in chatdb (got '$c1')"
ready=$(curl -fsS http://localhost:8082/actuator/health/readiness) || fail "chat-service readiness"
[[ $ready == '{"status":"UP"}' ]] || fail "chat-service readiness: $ready"
isolation=$(compose exec -T postgres psql -U postgres -tAc "SELECT string_agg(r || '->' || d || '=' || \
  has_database_privilege(r, d, 'CONNECT'), ' ' ORDER BY r, d) FROM unnest(ARRAY['auth','chat']) r, unnest(ARRAY['authdb','chatdb']) d")
[[ $isolation == "auth->authdb=true auth->chatdb=false chat->authdb=false chat->chatdb=true" ]] \
  || fail "database-per-service isolation broken (I7): $isolation"
echo "   chatdb: Flyway V1 applied; chat readiness (incl. db) UP; auth/chat roles can only open their own DB (P3.C1)"

echo "== auth API through the gateway (P2.C2)"
v2=$(compose exec -T postgres psql -U postgres -d authdb -tAc \
  "SELECT version || ':' || success FROM flyway_schema_history WHERE version = '2'")
[[ $v2 == "2:true" ]] || fail "Flyway V2 not applied in authdb (got '$v2')"
email="smoke-$(date +%s%N)@example.com"
# Random per run: the script is public, so a fixed password would be a published credential.
pw="smoke-$(head -c 18 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')"
call() { curl -s -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"email\":\"$2\",\"password\":\"$3\"}" "http://localhost:8080/api/auth/v1/$1"; }
[[ $(call register "$email" "$pw") == 201 ]] || fail "register != 201"
[[ $(call register "$email" "$pw") == 409 ]] || fail "duplicate register != 409"
[[ $(call login "$email" "$pw") == 200 ]] || fail "login != 200"
token=$(curl -s -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"password\":\"$pw\"}" \
  http://localhost:8080/api/auth/v1/login | sed -E 's/.*"accessToken":"([^"]+)".*/\1/')
b64url() { local s=${1//-/+}; s=${s//_//}; while (( ${#s} % 4 )); do s+="="; done; base64 -d <<<"$s" 2>/dev/null; }
kid=$(b64url "${token%%.*}" | sed -E 's/.*"kid":"([^"]+)".*/\1/')
if [[ -z $kid ]] || ! curl -fsS http://localhost:8080/api/auth/v1/jwks.json | grep -q "\"kid\":\"$kid\""; then
  fail "access token kid not published in JWKS"
fi
[[ $(b64url "$(cut -d. -f2 <<<"$token")") != *email* ]] || fail "access token carries the email"
[[ $(call login "$email" "wrong-password-123") == 401 ]] || fail "wrong password != 401"
[[ $(call login "nobody-$email" "wrong-password-123") == 401 ]] || fail "unknown email != 401"
echo "   V2 applied; register 201, duplicate 409, login 200 + RS256 token (kid in JWKS, no email), wrong password 401, unknown email 401"
cookie=$(curl -s -D - -o /dev/null -H 'Content-Type: application/json' \
  -d "{\"email\":\"$email\",\"password\":\"$pw\"}" http://localhost:8080/api/auth/v1/login \
  | tr -d '\r' | sed -nE 's/^[Ss]et-[Cc]ookie: refresh_token=([^;]+);.*/\1/p')
[[ ${#cookie} == 43 ]] || fail "login set no refresh cookie"
refresh() { curl -s -o /dev/null -D "$1" -w '%{http_code}' -X "$2" -H "Cookie: refresh_token=$3" \
  http://localhost:8080/api/auth/v1/refresh; }
hdrs=$(mktemp)
[[ $(refresh "$hdrs" POST "$cookie") == 200 ]] || fail "refresh != 200"
next=$(tr -d '\r' < "$hdrs" | sed -nE 's/^[Ss]et-[Cc]ookie: refresh_token=([^;]+);.*/\1/p')
[[ $(refresh /dev/null POST "$cookie") == 401 ]] || fail "replayed refresh != 401"
[[ $(refresh /dev/null DELETE "$next") == 204 ]] || fail "logout != 204"
[[ $(refresh /dev/null POST "$next") == 401 ]] || fail "refresh after logout != 401"
rm -f "$hdrs"
echo "   refresh cookie: rotate 200, replay 401, logout 204, refresh after logout 401 (P2.C4)"

echo "== RBAC + resource servers through the gateway (P2.C5)"
bearer() { curl -s -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"password\":\"$pw\"}" \
  http://localhost:8080/api/auth/v1/login | sed -E 's/.*"accessToken":"([^"]+)".*/\1/'; }
status() { curl -s -o /dev/null -w '%{http_code}' ${2:+-H "Authorization: Bearer $2"} "http://localhost:8080$1"; }
[[ $(status /api/chat/v1/me) == 401 ]] || fail "no token != 401"
[[ $(status /api/auth/v1/admin/stats) == 401 ]] || fail "admin without token != 401"
user_token=$(bearer "$email")
[[ $(status /api/chat/v1/me "$user_token") == 200 ]] || fail "USER on chat /me != 200 (chat re-validates via JWKS)"
[[ $(status /api/auth/v1/admin/stats "$user_token") == 403 ]] || fail "USER on admin != 403"
compose exec -T postgres psql -U postgres -d authdb -qc "UPDATE users SET roles = '{USER,ADMIN}' WHERE email = '$email'" >/dev/null
[[ $(status /api/auth/v1/admin/stats "$(bearer "$email")") == 200 ]] || fail "ADMIN on admin != 200"
# Flip the last signature char deterministically (setting it to a fixed char is a no-op 1 time in 64).
last=${user_token: -1}; [[ $last == A ]] && flip=B || flip=A
[[ $(status /api/chat/v1/me "${user_token%?}$flip") == 401 ]] || fail "tampered token != 401"
stale_header="Authorization: Bearer stale.or.garbage" # gitleaks:allow deliberately invalid token
[[ $(curl -s -o /dev/null -w '%{http_code}' -X POST -H "$stale_header" \
  http://localhost:8080/api/auth/v1/login -H 'Content-Type: application/json' \
  -d "{\"email\":\"$email\",\"password\":\"$pw\"}") == 200 ]] || fail "login with a stale bearer header != 200"
# No ADMIN accounts left behind (this script will also run against deployed envs at P6).
compose exec -T postgres psql -U postgres -d authdb -qc "DELETE FROM users WHERE email = '$email'" >/dev/null
echo "   no token 401, USER: chat /me 200 + admin 403, ADMIN: admin 200, tampered 401, stale header on login 200; smoke user deleted"

echo "== container hardening"
for s in "${services[@]}"; do
  uid=$(compose exec -T "$s" id -u)
  [[ $uid == 10001 ]] || fail "$s runs as uid $uid, expected 10001"
  owner=$(compose exec -T "$s" stat -c '%u' /app/BOOT-INF/lib)
  [[ $owner == 0 ]] || fail "$s app files owned by uid $owner, expected root (0)"
  if compose exec -T "$s" sh -c 'touch /app/probe' 2>/dev/null; then fail "$s can write /app"; fi
  nonjson=$(logs "$s" | grep -vc '^{' || true)
  [[ $nonjson == 0 ]] || fail "$s wrote $nonjson non-JSON log lines"
  echo "   $s: uid 10001, app files root-owned, root FS read-only, JSON-only logs"
done

echo "== idle memory"
mapfile -t ids < <(compose ps -q)
docker stats --no-stream --format '{{.Name}}: {{.MemUsage}}' "${ids[@]}" | sed 's/^/   /'

echo "== graceful stop: SIGTERM -> drain -> exit 143 (137 would mean SIGKILL)"
cid=$(compose ps -q chat-service)
stop_start=$(stamp)
start=$(now)
compose stop chat-service >/dev/null 2>&1
took=$(since "$start")
code=$(docker inspect -f '{{.State.ExitCode}}' "$cid")
oom=$(docker inspect -f '{{.State.OOMKilled}}' "$cid")
compose logs --no-log-prefix --since "$stop_start" chat-service | grep -q 'Graceful shutdown complete' \
  || fail "no graceful-shutdown log line from this stop"
[[ $code == 143 ]] || fail "chat-service exit code $code"
[[ $oom == false ]] || fail "chat-service was OOM-killed"
echo "   stopped in $took s, exit $code, OOMKilled=$oom"
compose up -d --wait chat-service >/dev/null 2>&1 || fail "chat-service did not come back healthy"

echo "PASS: core profile healthy. Stack left running; stop it with: docker compose --profile core stop"
