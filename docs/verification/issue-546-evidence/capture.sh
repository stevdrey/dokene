#!/usr/bin/env bash
# ABOUTME: Captures the plans and timings of dokene.count_follow_up_backlog (V54) on a synthetic ledger (issue 546),
# ABOUTME: before and after V55, on the same rows. Runs in a throwaway PostgreSQL container with no network, removed on exit.
set -Eeuo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
out="${1:?Usage: capture.sh <output directory>}"
mkdir -p "$out"
work="$(mktemp -d)"
image="$(sed -nE 's/^ *image: *(postgres:[^ ]+).*/\1/p' "$root/compose.yaml" | head -1)"
name="dokene-issue-546-$$"
count="SELECT * FROM dokene.count_follow_up_backlog(:'payload', :'signature', 100000);"

password() { od -An -N16 -tx1 /dev/urandom | tr -d ' \n'; }
sql() { docker exec -i "$name" psql -X -q -v ON_ERROR_STOP=1 -U postgres "$@"; }
wait_ready() {
  # Over TCP: during its first start the image runs a temporary server that listens on the socket only.
  for _ in $(seq 60); do docker exec "$name" pg_isready -q -h 127.0.0.1 -U postgres && return; sleep 1; done
  echo "PostgreSQL did not start" >&2
  return 1
}
# An empty shared buffer pool. The operating system's file cache stays warm.
restart() { docker restart "$name" >/dev/null; wait_ready; }

# Signs a capability with the run's own random key, then becomes the runtime role, as the application does.
sign_in() {
  cat <<'SQL'
SELECT 'maintenance|capture|00000000-0000-0000-0000-000000000005|' || floor(extract(epoch FROM now()) + 60)::bigint
    || '|' || md5(random()::text) AS payload \gset
SELECT encode(dokene.hmac(convert_to(:'payload', 'UTF8'), signing_key, 'sha256'), 'hex') AS signature
    FROM dokene.tenant_context_signing_keys WHERE key_id = 'capture' \gset
SET SESSION AUTHORIZATION dokene_runtime;
SQL
}

answer() { { sign_in; echo "$count"; } | sql -x -d "$1"; }

# No instrumentation. From the sixth call on one connection PostgreSQL may switch to a cached generic plan.
timings() {
  { sign_in; echo '\timing on'; for _ in $(seq 11); do echo "$count"; done; } | sql -d "$1" \
    | sed -nE 's/^Time: ([0-9.]+) ms.*/\1/p' | paste -sd' '
}

# auto_explain logs the statement inside the function as it really runs: definer rights, row level security, variables.
plan() {
  { cat <<SQL
LOAD 'auto_explain';
SET plan_cache_mode = $2;
SET client_min_messages = notice;
SET auto_explain.log_level = notice;
SET auto_explain.log_analyze = on;
SET auto_explain.log_buffers = on;
SET auto_explain.log_nested_statements = on;
SET auto_explain.log_parameter_max_length = 0;
SQL
    sign_in
    # Only a superuser may change this one, so the session returns to itself for a moment.
    echo 'RESET SESSION AUTHORIZATION; SET auto_explain.log_min_duration = 0; SET SESSION AUTHORIZATION dokene_runtime;'
    echo "$count"; } | sql -d "$1" 2>&1 \
    | awk '/^NOTICE:/ {if (text ~ /InitPlan/) printf "%s", text; text = ""} {text = text $0 "\n"}' \
    | sed -n '/^Result/,$p'
}

# Applies the migrations whose version is between $2 and $3, as the migration role, each in a transaction as Flyway does.
migrate() {
  { echo 'SET ROLE dokene_migration;'
    find "$root/backend/src/main/resources/db/migration" -name 'V*.sql' | sort -V | while read -r file; do
      version="$(basename "$file" | sed -E 's/^V([0-9]+)__.*/\1/')"
      if ((version >= $2 && version <= $3)); then echo 'BEGIN;'; cat "$file"; printf '\nCOMMIT;\n'; fi
    done; } | sql -d "$1" >/dev/null
}

scenario() {
  local db="$1"
  shift
  echo "Loading $db" >&2
  sql -c "CREATE DATABASE $db" -c "GRANT CONNECT, CREATE ON DATABASE $db TO dokene_migration"
  # The migrations are applied with psql, so a stand-in takes the place of Flyway's own table, which V34 grants on.
  sql -d "$db" -c 'SET ROLE dokene_migration' -c 'CREATE SCHEMA dokene' \
    -c 'CREATE TABLE dokene.flyway_schema_history (installed_rank INTEGER PRIMARY KEY)'
  migrate "$db" 1 54
  sql -d "$db" -c "INSERT INTO dokene.tenant_context_signing_keys (key_id, signing_key)
    VALUES ('capture', dokene.gen_random_bytes(32))"
  sql -d "$db" "$@" < "$here/dataset.sql"
  capture "$db" v54 "$*"
  local started
  started="$(date +%s%N)"
  migrate "$db" 55 55
  echo "Applied V55 to $db in $((($(date +%s%N) - started) / 1000000)) ms" >&2
  capture "$db" v55 "$*"
}

capture() {
  local db="$1"
  echo "Capturing $db at $2" >&2
  { echo "# Scenario $db, schema $2: $3"
    echo "# Source $(git -C "$root" describe --always --dirty --abbrev=40 --exclude '*'), image $image, platform $platform"
    sql -d "$db" -c 'SHOW server_version' -c 'SHOW shared_buffers' \
      -c 'SELECT status, count(*) AS tenants FROM dokene.tenants GROUP BY status ORDER BY status' \
      -c 'SELECT state, count(*) AS items FROM dokene.follow_up_work_items GROUP BY state ORDER BY state' \
      -c "SELECT pg_size_pretty(pg_relation_size('dokene.follow_up_work_items')) AS ledger_heap" \
      -c "SELECT relname AS index, pg_size_pretty(pg_relation_size(oid)) AS size FROM pg_class
          WHERE relname LIKE 'ix_follow_up_work_items_%' ORDER BY relname"
    echo '## Answer at max_count 100000'
    answer "$db"
    restart
    echo '## Eleven calls on one connection after a server restart, no instrumentation, milliseconds'
    timings "$db"
    for mode in force_custom_plan force_generic_plan; do
      printf '\n## EXPLAIN (ANALYZE, BUFFERS) inside the function, %s\n' "$mode"
      plan "$db" "$mode"
    done; } > "$work/$db-$2.txt"
  # A filter that finds nothing exits 0, so only a complete file may replace one that is already there.
  "$here/check-capture.sh" "$work/$db-$2.txt" "$db at $2"
  mv "$work/$db-$2.txt" "$out/$db-$2.txt"
}

# fsync and max_wal_size only shorten the load: the measured call writes nothing. Planner settings are the defaults.
trap 'docker rm -fv "$name" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
platform="$(docker version --format '{{.Server.Os}}/{{.Server.Arch}}')"
POSTGRES_PASSWORD="$(password)" DOKENE_DB_MIGRATION_PASSWORD="$(password)" DOKENE_DB_RUNTIME_PASSWORD="$(password)" \
  docker run -d --name "$name" --network none --shm-size 256m -e POSTGRES_DB=postgres -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD -e DOKENE_DB_MIGRATION_PASSWORD -e DOKENE_DB_RUNTIME_PASSWORD "$image" \
  -c fsync=off -c max_wal_size=8GB >/dev/null
wait_ready
docker exec -i "$name" bash < "$root/infra/docker/postgres/init/01-create-database-roles.sh"

scenario below_cap -v pending=20000 -v retry_due=5000 -v claimed=2000 -v exhausted=3000
scenario above_cap -v pending=160000 -v retry_due=60000 -v claimed=40000 -v exhausted=30000
