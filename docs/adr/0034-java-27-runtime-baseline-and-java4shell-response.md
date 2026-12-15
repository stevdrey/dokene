# ADR 0034: Java 27 Runtime Baseline and the Java4Shell Response

## Status

Accepted. Issue: [#429](https://github.com/stevdrey/dokene/issues/429), part of epic [#305](https://github.com/stevdrey/dokene/issues/305). Issue [#432](https://github.com/stevdrey/dokene/issues/432) amended decision 3 (see the amendment below): the backend image now runs the official fixed images without the mitigation flag.

It replaces the Java 26 baseline named in [ADR 0015](0015-structured-next-best-action-recommendation-contracts.md) and [ADR 0022](0022-containerized-local-environment.md); those ADRs are otherwise unchanged.

## Context

Java4Shell (CVE-2026-114938), disclosed on 2026-11-17, is memory corruption in the HotSpot Base64 decoder intrinsic, reachable through `java.util.Base64.Decoder` on x86-64 hosts with AVX-512 VBMI. Vendors shipped fixes for 17, 21, 25 and 27. Java 26, the project's baseline, gets none: it no longer receives updates. The backend decodes client-supplied cursors with `Base64.getUrlDecoder()`, so the input is reachable. Details: [java4shell-cve-2026-114938.md](../security/java4shell-cve-2026-114938.md).

Two supported targets had a fixed build: Java 27 (27.0.1.1) and Java 25 LTS (25.0.5.1). On 2026-11-20 the official Temurin container images of both lines still held the unfixed build. The fixed Temurin 27 binaries were published for x64 (used by `setup-java`) but not yet for aarch64, which is why no official image existed.

## Decision

1. **Java 27 is the baseline.** The Gradle toolchain, CI and the backend image move from 26 to 27. Java 27 needs no source change (the full test suite passes) and keeps every language feature the code uses. Moving to 25 LTS would have removed features the code may already use and is a larger, separate decision.
2. **CI requires a fixed JDK.** Each `setup-java` step uses `check-latest: true`, so a cached older build on the runner is not reused, and the job then runs `scripts/check-java4shell-runtime.sh --require-patched`, which fails unless the JDK is a vendor-fixed build.
3. **The backend runtime ships the vendor fix where one exists, and every JVM runs mitigated.** On linux/amd64 the runtime stage replaces the image's JRE with the fixed Temurin `27.0.1.1+4` JRE, downloaded by URL with `ADD --checksum` (the SHA-256 published by Adoptium), and the build fails unless that JRE reports 27.0.1.1. linux/arm64, not listed as affected, keeps the official image's JRE. In addition, every JVM started from the backend image starts with `-XX:-UseBASE64Intrinsics`: on the java command line of `entrypoint.sh` and of the compose `migrate` service (an override of `JAVA_TOOL_OPTIONS` cannot remove it) and in `JAVA_TOOL_OPTIONS` (which covers other java invocations, including the Gradle build stage). The flag stays until the digests point at official images with a fixed build for both platforms; on the fixed x64 JRE it is defense in depth.
4. **Third-party Java images take the vendor fix.** Keycloak moves to `26.8.2-3`, which ships Red Hat OpenJDK 21.0.13.1. When a vendor image has no fix yet, the same flag goes into its JVM options (`JAVA_OPTS_APPEND` for Keycloak).
5. **One script answers "is this JVM exposed".** `scripts/check-java4shell-runtime.sh` reads the version, vendor, architecture and the effective `UseBASE64Intrinsics` value from the JVM itself and prints `PATCHED`, `NOT_AFFECTED`, `MITIGATED` or `VULNERABLE`. CI, the image verification and operators use it.

## Consequences

- On amd64 the backend image ships the vendor-fixed JRE. The arm64 image and the build stage JDK are unfixed builds with the vulnerable intrinsic off. The pinned x64 archive is a build input Dependabot does not update; it is replaced by the official image digest bump once both platforms are rebuilt (tracked in the security page).
- Base64 decoding in the mitigated JVM runs in plain Java code: slower, but the backend decodes only short cursors.
- CodeQL supports Java up to 26, so its job compiles with `--release 26` (`-PcodeqlJavaRelease=26`) on the fixed JDK 27 until CodeQL supports 27; the code cannot use a Java 27 language feature before then.
- Java 27 is not LTS. Its support ends when Java 28 ships; the baseline after that is a new decision.
- A version table of fixed builds lives in the script. A future advisory for the same bug means editing that table.

## Amendment: official fixed images, mitigation flag dropped (issue 432)

Issue [#432](https://github.com/stevdrey/dokene/issues/432). On 2026-12-08 `eclipse-temurin:27-jdk` and `27-jre` held the vendor-fixed Temurin `27.0.1.1+4` for both linux/amd64 and linux/arm64.

1. **The backend image pins the official fixed images.** Decision 3 is replaced: the build and the runtime stage use the official digests, and the `jre-fixed-x64` stage, the per-platform JRE swap and the checksum-pinned archive are removed. Both platforms ship the same vendor-fixed build, and Dependabot updates it like every other pin.
2. **`-XX:-UseBASE64Intrinsics` is dropped from the backend image.** No JVM the image builds with or ships is an unfixed build any more, so the interim mitigation protects nothing it did not already fix. The flag left the build stage and runtime `JAVA_TOOL_OPTIONS`, `entrypoint.sh`, and the compose `migrate` entrypoint. The `jcmd` of the issue 311 verification script keeps it, because its JDK image can be overridden. Keeping it in the image as defense in depth was rejected: it costs the Base64 intrinsic, and the guard that matters is the build version. Each stage of the image fails the build unless its JVM reports a Temurin 27 GA version of 27.0.1.1 or later (`infra/docker/backend/java4shell-guard.sh`, tested offline by `scripts/tests/java4shell-guard-test.sh`), and `scripts/check-java4shell-runtime.sh --require-patched` checks the built runtime image (and the `27-jdk` build stage when its pin changes). Invariant 42 is unchanged: an image whose JDK has no fix still starts every JVM with the flag.
3. **CodeQL stays on `--release 26`.** The CodeQL CLI release did not yet support Java 27 (support merged, not released). Removing that exception is issue [#541](https://github.com/stevdrey/dokene/issues/541).

Consequences of the amendment:

- The first consequence above is superseded: both platforms ship the vendor-fixed build, no archive outside Dependabot's reach remains, and the image's `JAVA_VERSION` matches the JRE it ships.
- The second consequence is superseded: Base64 decoding uses the intrinsic again, on a fixed build.
- A digest bump must keep 27.0.1.1 or later. The image build fails otherwise (including in the `backup-restore-rehearsal` job of `.github/workflows/scripts.yml`, which builds the backend image on linux/amd64), and no workflow runs `scripts/check-java4shell-runtime.sh --require-patched` inside the built image or against the `27-jdk` build stage (or builds linux/arm64), so the reviewer of a bump runs that check ([build-input-pinning.md](../security/build-input-pinning.md)).
