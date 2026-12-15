#!/usr/bin/env bash
# Offline tests for infra/docker/backend/java4shell-guard.sh (issue 432, CVE-2026-114938), the version guard each stage
# of the backend Dockerfile runs. A stub `java` prints the java.runtime.version line a real JVM prints for
# `-XshowSettings:properties -version`, so no JDK, network or Docker is needed.
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GUARD="$ROOT_DIR/infra/docker/backend/java4shell-guard.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

FAILURES=0
pass() { printf 'ok   %s\n' "$1"; }
fail() { printf 'FAIL %s\n' "$1"; FAILURES=$((FAILURES + 1)); }

# stub <name> <properties line or empty> [exit code]: writes a fake launcher and prints its path.
stub() {
  local path="$WORK/$1"
  printf '#!/usr/bin/env bash\ncat >&2 <<"PROPS"\nProperty settings:\n    java.vendor = Eclipse Adoptium\n%s\nPROPS\necho "openjdk version \\"x\\"" >&2\nexit %s\n' \
    "$2" "${3:-0}" >"$path"
  chmod +x "$path"
  printf '%s' "$path"
}

# expect <name> <exit code> <version line> [stub exit code]
expect() {
  local name="$1" want="$2" java out rc
  java="$(stub "$(printf '%s' "$name" | tr -c 'a-zA-Z0-9' _)" "$3" "${4:-0}")"
  out="$(JAVA4SHELL_GUARD_JAVA="$java" "$GUARD" 2>&1)"; rc=$?
  if [ "$rc" = "$want" ]; then pass "$name"; else fail "$name (exit $rc, want $want)"; printf '%s\n' "$out" | sed 's/^/     /'; fi
}

v() { printf '    java.runtime.version = %s' "$1"; }

# Fixed builds.
expect "fixed 27.0.1.1+4 (current pins)" 0 "$(v 27.0.1.1+4)"
expect "later patch 27.0.1.2+1" 0 "$(v 27.0.1.2+1)"
expect "later update 27.0.2+7" 0 "$(v 27.0.2+7)"
expect "later five-part 27.0.1.1.1+2" 0 "$(v 27.0.1.1.1+2)"

# Unfixed builds.
expect "unfixed 27.0.1.0.2+1 (old pins)" 1 "$(v 27.0.1.0.2+1)"
expect "unfixed 27.0.1+8" 1 "$(v 27.0.1+8)"
expect "unfixed GA 27+35" 1 "$(v 27+35)"

# Missing, malformed or qualified versions.
expect "no java.runtime.version" 1 ""
expect "empty java.runtime.version" 1 "$(v '')"
expect "java fails to start" 1 "$(v 27.0.1.1+4)" 1
expect "early-access 27.0.2-ea+3" 1 "$(v 27.0.2-ea+3)"
expect "qualified 27.0.1.1-beta+4" 1 "$(v 27.0.1.1-beta+4)"
expect "no build number 27.0.1.1" 1 "$(v 27.0.1.1)"
expect "trailing text 27.0.1.1+4x" 1 "$(v 27.0.1.1+4x)"
expect "too many parts 27.0.1.1.1.1+4" 1 "$(v 27.0.1.1.1.1+4)"
expect "non-numeric 27.0.x.1+4" 1 "$(v 27.0.x.1+4)"
expect "other feature 28.0.1+2" 1 "$(v 28.0.1+2)"
expect "prefix match 270.0.1.1+4" 1 "$(v 270.0.1.1+4)"

if [ "$FAILURES" -ne 0 ]; then
  echo "$FAILURES test(s) failed" >&2
  exit 1
fi
echo "all java4shell guard tests passed"
