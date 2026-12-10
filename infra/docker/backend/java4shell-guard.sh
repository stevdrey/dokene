#!/usr/bin/env bash
# Java4Shell build guard (CVE-2026-114938, issue 432). Each stage of infra/docker/backend/Dockerfile runs it through a
# bind mount, so a digest bump to a JVM older than the vendor-fixed 27.0.1.1 fails the build instead of shipping.
#
# Accepts only a Temurin 27 GA version string, 27[.interim[.update[.patch[.n]]]]+build (for example 27.0.1.1+4), that is
# 27.0.1.1 or later. Anything else fails: no version, an early-access or other qualified build (27.0.2-ea+3,
# 27.0.1.1-beta+4), a malformed string, or another feature release (the pins are 27-jdk and 27-jre).
# This numeric check does not prove where the image came from: the digest review and the in-image
# scripts/check-java4shell-runtime.sh --require-patched run of docs/security/build-input-pinning.md still apply.
# scripts/tests/java4shell-guard-test.sh tests it offline.
set -Eeuo pipefail

java_bin="${JAVA4SHELL_GUARD_JAVA:-java}"
version=""
if output="$("$java_bin" -XshowSettings:properties -version 2>&1)"; then
  while IFS= read -r line; do
    trimmed="${line#"${line%%[![:space:]]*}"}"
    if [[ "$trimmed" == "java.runtime.version = "* ]]; then
      version="${trimmed#* = }"
      break
    fi
  done <<<"$output"
fi

fail() {
  echo "Java4Shell guard: JVM ${version:-unknown} is not a Java4Shell-fixed build (27.0.1.1 or later): $1" >&2
  exit 1
}

[[ -n "$version" ]] || fail "java.runtime.version not reported"
[[ "$version" =~ ^27(\.[0-9]+){0,4}\+[0-9]+$ ]] || fail "not a Temurin 27 GA version string"

IFS=. read -r _ interim update patch _ <<<"${version%%+*}.0.0.0"
if ((10#$interim != 0)); then
  ((10#$interim > 0)) || fail "older than 27.0.1.1"
elif ((10#$update != 1)); then
  ((10#$update > 1)) || fail "older than 27.0.1.1"
else
  ((10#$patch >= 1)) || fail "older than 27.0.1.1"
fi

echo "Java4Shell guard: JVM ${version} is a fixed build (27.0.1.1 or later)"
