# Issue #432 Official Java4Shell-fixed Temurin 27 images: verification record

Status: single PR, part of epic [#305](https://github.com/stevdrey/dokene/issues/305), closing [#432](https://github.com/stevdrey/dokene/issues/432), the follow-up of [#429](https://github.com/stevdrey/dokene/issues/429). Assessment: [java4shell-cve-2026-114938.md](../security/java4shell-cve-2026-114938.md). Decision: [ADR 0034](../adr/0034-java-27-runtime-baseline-and-java4shell-response.md), amendment for issue 432. Rule: [security invariant 42](../security/security-invariants.md). Earlier evidence: [issue 429 verification record](issue-429-java4shell-verification.md).

This record is sanitized. It holds no exploit input, no credential and no host detail beyond the presence or absence of one CPU flag.

## Environment

- **Run:** 2026-12-08, branch `432-official-fixed-temurin-images`, based on `main` at `c6ebf6df`.
- **Host:** Linux 7.3.7 (Fedora 45), x86-64, Docker 29.10.1 (BuildKit 0.35.1), GNU bash 5.3, ShellCheck. The host CPU does not report `avx512vbmi`, so nothing here exercised the vulnerable intrinsic.
- **Not available here:** arm64 emulation (no `binfmt_misc` handler for aarch64). linux/arm64 evidence is static: the JRE and JDK `release` files read from the arm64 variants of the pinned indexes, without running them.

## Trigger

`docker buildx imagetools inspect eclipse-temurin:<tag> --format '{{json .Image}}'` on 2026-12-08:

| Tag | linux/amd64 `JAVA_VERSION` | linux/arm64 `JAVA_VERSION` | Image config created (amd64 / arm64) |
| --- | --- | --- | --- |
| `27-jre` | `jdk-27.0.1.1+4` | `jdk-27.0.1.1+4` | 2026-12-02 / 2026-12-02 |
| `27-jdk` | `jdk-27.0.1.1+4` | `jdk-27.0.1.1+4` | 2026-12-02 / 2026-12-02 |

The `ppc64le`, `s390x` and `windows/amd64` entries report the same version; the backend image builds only for linux/amd64 and linux/arm64.

## Pins

Evidence rows in the format of [build-input-pinning.md](../security/build-input-pinning.md). Both are OCI image indexes (`application/vnd.oci.image.index.v1+json`) listing `linux/amd64` and `linux/arm64`.

| file:line | image | tag | index digest | platforms confirmed | resolved on | method |
| --- | --- | --- | --- | --- | --- | --- |
| `infra/docker/backend/Dockerfile:9` | `eclipse-temurin` | `27-jdk` | `sha256:efb718e704212897cae823d91ac5cc9ce4597419c39449299faee2eadbc8294a` | amd64, arm64 | 2026-12-08 | `docker buildx imagetools inspect` |
| `infra/docker/backend/Dockerfile:29` | `eclipse-temurin` | `27-jre` | `sha256:3c6bf5a5c6d9365435904811c1909a6e34a6a10e9244a77443eebc9291d4f0c7` | amd64, arm64 | 2026-12-08 | `docker buildx imagetools inspect` |

Removed: the `jre-fixed-x64` stage, its second `27-jre` pin and the `ADD --checksum` line for `OpenJDK27U-jre_x64_linux_hotspot_27.0.1.1_4.tar.gz`. No downloaded archive remains in any Dockerfile.

## Mitigation flag decision

`-XX:-UseBASE64Intrinsics` was removed from the backend image (build stage and runtime `JAVA_TOOL_OPTIONS`, `entrypoint.sh`), and the compose `migrate` entrypoint. The `jcmd` of `scripts/verify-issue-311-anonymous-sessions.sh` keeps `-J-XX:-UseBASE64Intrinsics`, because `DOKENE_VERIFY_JDK_IMAGE` may name an unfixed JDK. Reason: every JVM involved is now a vendor-fixed build on both platforms, so the interim mitigation adds nothing invariant 42 requires and costs the Base64 intrinsic. The rationale is in the ADR 0034 amendment. `scripts/tests/provider-test-double-test.sh` pins the new image values.

## Runtime evidence

`dokene-backend:issue432`, built with `docker build --no-cache --platform linux/amd64` from this tree (rebuilt on 2026-12-09 after the review fixes added the build guard). Exported manifest list digest `sha256:657c4a7d74e0…`, which `docker image inspect --format '{{.Id}}'` reports with the containerd image store; linux/amd64 manifest `sha256:371591544922…`, image config `sha256:403b75c7a56c…`. `scripts/check-java4shell-runtime.sh` was mounted read-only into the containers.

| Runtime | JVM build | `UseBASE64Intrinsics` | Script status | Exit |
| --- | --- | --- | --- | --- |
| Backend image (linux/amd64), image defaults, `--require-patched` | Temurin `27.0.1.1+4` | `true` | `PATCHED` | 0 |
| Backend image (linux/amd64), `JAVA_TOOL_OPTIONS` emptied, `--require-patched` | Temurin `27.0.1.1+4` | `true` | `PATCHED` | 0 |
| Build stage image `27-jdk` (linux/amd64), `--require-patched` | Temurin `27.0.1.1+4` | `true` | `PATCHED` | 0 |

- `/opt/java/openjdk/release` in the amd64 image reads `IMPLEMENTOR_VERSION="Temurin-27.0.1.1+4"`, and the image environment reads `JAVA_VERSION=jdk-27.0.1.1+4` and `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`.
- Started with `java -jar /app/dokene.jar`, the application logged `Starting DokeneApplication … using Java 27.0.1.1` before stopping for lack of a database.
- The build log has no `UseBASE64Intrinsics` line: no build stage JVM picks up the flag.
- `docker compose config` resolves the `migrate` entrypoint to `java -Dloader.main=… -cp /app/dokene.jar …PropertiesLauncher`.
- linux/arm64 (static): `docker create --platform linux/arm64` of each pinned index, then `/opt/java/openjdk/release` read with `docker cp`. Both `27-jre` and `27-jdk` report `IMPLEMENTOR_VERSION="Temurin-27.0.1.1+4"`, `JAVA_RUNTIME_VERSION="27.0.1.1+4"`, `OS_ARCH="aarch64"`. The backend image itself was not built for arm64 here; its runtime stage adds only the application jar, the entrypoint and a user on top of that JRE.

## Checks

| Id | Kind | Command | Result |
| --- | --- | --- | --- |
| C1 | automated | `./scripts/check-image-pins.sh` | exit 0 |
| C2 | automated | `./scripts/tests/check-image-pins-test.sh` | all checks passed |
| C3 | automated | `./scripts/tests/provider-test-double-test.sh` | all provider test double checks passed |
| C4 | automated | `./scripts/tests/check-java4shell-runtime-test.sh` | all checks passed |
| C5 | automated | `./scripts/tests/dev-env-smoke.sh` | exit 0 |
| C6 | automated | `shellcheck -x` on `entrypoint.sh`, `verify-issue-311-anonymous-sessions.sh`, `provider-test-double-test.sh` | clean |
| C7 | live | `docker build --no-cache --platform linux/amd64` of the backend image, then the guard with `--require-patched` inside it | built; `27.0.1.1+4`, `PATCHED` |
| C8 | live | arm64 `release` files of the pinned `27-jre` and `27-jdk` | `27.0.1.1+4`, `aarch64` |
| C10 | live | the build guard: `docker build --target build` of a copy of the Dockerfile whose `27-jdk` pin is the unfixed `sha256:5e6d9093…` (27.0.1.0.2) | refused: `JVM 27.0.1.0.2 is not a Java4Shell-fixed build`, exit 1; with the real pins both guard steps pass |
| C9 | not-run | linux/arm64 build of the backend image and the guard inside it | no arm64 emulation on this host |

## Not in this change

The CodeQL job keeps `-PcodeqlJavaRelease=26`: CodeQL CLI v2.27.6, the latest release on 2026-12-08, lists Java 7 to 26 (Java 27 support is merged in `github/codeql` but not released). Tracked in [#541](https://github.com/stevdrey/dokene/issues/541).
