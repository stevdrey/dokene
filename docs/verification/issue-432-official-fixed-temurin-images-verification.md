# Issue #432 Official Java4Shell-fixed Temurin 27 images: verification record

Status: single PR, part of epic [#305](https://github.com/stevdrey/dokene/issues/305), closing [#432](https://github.com/stevdrey/dokene/issues/432), the follow-up of [#429](https://github.com/stevdrey/dokene/issues/429). Assessment: [java4shell-cve-2026-114938.md](../security/java4shell-cve-2026-114938.md). Decision: [ADR 0034](../adr/0034-java-27-runtime-baseline-and-java4shell-response.md), amendment for issue 432. Rule: [security invariant 42](../security/security-invariants.md). Earlier evidence: [issue 429 verification record](issue-429-java4shell-verification.md).

**Update (2026-12-14):** the linux/arm64 gap described below is closed. The backend image was built on a native arm64 runner and passed both guards and `--require-patched` inside it: [issue 544 verification record](issue-544-arm64-backend-image-verification.md). The text below is left as recorded on 2026-12-09.

This record is sanitized. It holds no exploit input, no credential and no host detail beyond the presence or absence of one CPU flag.

## Environment

- **Round 1 run:** 2026-12-08, branch `432-official-fixed-temurin-images`, based on `main` at `c6ebf6df` (candidate `830faf31`, tree `1b10dbcc`).
- **Round 2 run:** 2026-12-09, after two review rounds (`35d3b68b`, `ba95eb89`) and a merge of `main` at `1eadf9b0` (#528, Tomcat 11.0.29) as `c8533086`, tree `be59f0348f41`. That is the tree of the merge commit `4d77609` that CI tested green. The round 2 changes (the guard script, its test and the documentation) come on top of it; the final head and tree are in the PR description and the independent verdict. Image inputs of the round 2 build: `backend/` tree `949f898e30d3`, `infra/docker/backend/` tree `2eb2836afeb6`.
- **Host:** Linux 7.3.7 (Fedora 45), x86-64, Docker 29.10.1 (BuildKit 0.35.1), GNU bash 5.3, ShellCheck. The host CPU does not report `avx512vbmi`, so nothing here exercised the vulnerable intrinsic.
- **Not available here:** arm64 emulation (no `binfmt_misc` handler for aarch64), and the owner declined registering QEMU on this host. linux/arm64 evidence is static: the JRE and JDK `release` files read from the arm64 variants of the pinned indexes, without running them. The owner accepted that gap for #432; the arm64 build and in-image check are tracked in [#544](https://github.com/stevdrey/dokene/issues/544). Acceptance criterion 1 (an image on each architecture passes `--require-patched` inside it) is therefore **not verified on linux/arm64**.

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
| `infra/docker/backend/Dockerfile:28` | `eclipse-temurin` | `27-jre` | `sha256:3c6bf5a5c6d9365435904811c1909a6e34a6a10e9244a77443eebc9291d4f0c7` | amd64, arm64 | 2026-12-08 | `docker buildx imagetools inspect` |

Kept on purpose: on 2026-12-09 both pins still resolve to indexes whose linux/amd64 and linux/arm64 entries report `JAVA_VERSION=jdk-27.0.1.1+4`. The tags have since moved to newer indexes (`27-jdk` `sha256:7999c21b…`, `27-jre` `sha256:bd068e7b…`) with the same Temurin build. The recorded digests are immutable and hold the intended fixed build, so they are not bumped only for recency; later updates come through Dependabot or the manual pin steps.

Removed: the `jre-fixed-x64` stage, its second `27-jre` pin and the `ADD --checksum` line for `OpenJDK27U-jre_x64_linux_hotspot_27.0.1.1_4.tar.gz`. No downloaded archive remains in any Dockerfile.

## Mitigation flag decision

`-XX:-UseBASE64Intrinsics` was removed from the backend image (build stage and runtime `JAVA_TOOL_OPTIONS`, `entrypoint.sh`), and the compose `migrate` entrypoint. The `jcmd` of `scripts/verify-issue-311-anonymous-sessions.sh` keeps `-J-XX:-UseBASE64Intrinsics`, because `DOKENE_VERIFY_JDK_IMAGE` may name an unfixed JDK. Reason: every JVM involved is now a vendor-fixed build on both platforms, so the interim mitigation adds nothing invariant 42 requires and costs the Base64 intrinsic. The rationale is in the ADR 0034 amendment. `scripts/tests/provider-test-double-test.sh` pins the new image values.

## Runtime evidence

`dokene-backend:issue432`, built in round 2 (2026-12-09) with `docker build --no-cache --platform linux/amd64 -f infra/docker/backend/Dockerfile --build-context entrypoint=infra/docker/backend backend` from the image inputs named under Environment. With the containerd image store:

| Identity | Digest |
| --- | --- |
| Exported image index (`docker image inspect --format '{{.Id}}'`) | `sha256:b84a231af521a22a9f51f7ebe71e7feae600259f4f538ad056e6837f17303039` |
| linux/amd64 image manifest | `sha256:c10d463ed2684669e8e73817e9b073121a3452d454a1b911d9073b909ad46df7` |
| linux/amd64 image config | `sha256:e847c0c9344e13e79cc480c34833cb0072c2e60e1bbd77aff1492f58e72e159d` |

The build of 2026-12-09 after the first review (round 1 fixes, `35d3b68b`) recorded only abbreviated digests (index `sha256:657c4a7d74e0…`, amd64 manifest `sha256:371591544922…`, config `sha256:403b75c7a56c…`); their full values were not kept. That image is not the round 2 image, whose guard steps differ. `scripts/check-java4shell-runtime.sh` was mounted read-only into the containers.

| Runtime | JVM build | `UseBASE64Intrinsics` | Script status | Exit |
| --- | --- | --- | --- | --- |
| Backend image (linux/amd64), image defaults, `--require-patched` | Temurin `27.0.1.1+4` | `true` | `PATCHED` | 0 |
| Backend image (linux/amd64), `JAVA_TOOL_OPTIONS` emptied, `--require-patched` | Temurin `27.0.1.1+4` | `true` | `PATCHED` | 0 |
| Build stage image `27-jdk` (linux/amd64), `--require-patched` | Temurin `27.0.1.1+4` | `true` | `PATCHED` | 0 |

- `/opt/java/openjdk/release` in the amd64 image reads `IMPLEMENTOR_VERSION="Temurin-27.0.1.1+4"`, and the image environment reads `JAVA_VERSION=jdk-27.0.1.1+4` and `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`.
- Started with `java -jar /app/dokene.jar`, the application logged `Starting DokeneApplication … using Java 27.0.1.1` before stopping for lack of a database.
- Both guard steps logged `Java4Shell guard: JVM 27.0.1.1+4 is a fixed build (27.0.1.1 or later)`.
- The application startup line is from the round 1 build. Round 2 changed only the guard steps, which add no layer content (bind mount), so it was not rerun.
- The build log has no `UseBASE64Intrinsics` line: no build stage JVM picks up the flag.
- `docker compose config` resolves the `migrate` entrypoint to `java -Dloader.main=… -cp /app/dokene.jar …PropertiesLauncher`.
- linux/arm64 (static): `docker create --platform linux/arm64` of each pinned index, then `/opt/java/openjdk/release` read with `docker cp`. Both `27-jre` and `27-jdk` report `IMPLEMENTOR_VERSION="Temurin-27.0.1.1+4"`, `JAVA_RUNTIME_VERSION="27.0.1.1+4"`, `OS_ARCH="aarch64"`. The backend image itself was not built for arm64 here; its runtime stage adds only the application jar, the entrypoint and a user on top of that JRE.

## Checks

Round 2 ids. C1 to C9 keep their round 1 meaning; C10 to C13 are new or replace round 1 runs. "Round" says which tree a result belongs to.

| Id | Kind | Command | Round | Result |
| --- | --- | --- | --- | --- |
| C1 | automated | `./scripts/check-image-pins.sh` | 2 | exit 0 |
| C2 | automated | `./scripts/tests/check-image-pins-test.sh` | 2 | all checks passed |
| C3 | automated | `./scripts/tests/provider-test-double-test.sh` | 2 | all provider test double checks passed |
| C4 | automated | `./scripts/tests/check-java4shell-runtime-test.sh` | 2 | all checks passed |
| C5 | automated | `./scripts/tests/dev-env-smoke.sh` | 1 | exit 0 (`compose.yaml` and `.env.example` unchanged since) |
| C6 | automated | `shellcheck -x` on `entrypoint.sh`, `java4shell-guard.sh`, `java4shell-guard-test.sh`, `verify-issue-311-anonymous-sessions.sh`, `provider-test-double-test.sh` | 2 | clean |
| C7 | live | `docker build --no-cache --platform linux/amd64` of the backend image, then `--require-patched` inside it (default and emptied `JAVA_TOOL_OPTIONS`) and in the pinned `27-jdk` image | 2 | built, both guards passed; `27.0.1.1+4`, `PATCHED`, exit 0 in all three |
| C8 | live | arm64 `release` files of the pinned `27-jre` and `27-jdk` | 1 | `27.0.1.1+4`, `aarch64` (pins unchanged since) |
| C9 | not-run | linux/arm64 build of the backend image and `--require-patched` inside it | – | no arm64 emulation on this host; owner-accepted gap, [#544](https://github.com/stevdrey/dokene/issues/544) |
| C10 | live | JDK negative control: a copy of the Dockerfile whose `27-jdk` pin is the unfixed `sha256:5e6d9093…` (27.0.1.0.2+1), `27-jre` unchanged, full `docker build --no-cache` | 2 | build-stage guard refused `27.0.1.0.2+1` (`older than 27.0.1.1`), runtime guard passed, no packaging step ran, no image; exit 1 |
| C11 | live | JRE negative control: a copy whose `27-jre` pin is the unfixed `sha256:acfb350b…` (27.0.1.0.2+1), `27-jdk` unchanged | 2 | runtime-stage guard refused `27.0.1.0.2+1`, build-stage guard passed, no image; exit 1 |
| C12 | automated | `./scripts/tests/java4shell-guard-test.sh` (fixed, unfixed, missing, malformed, early-access and qualified versions; also run in CI) | 2 | all 18 cases passed |
| C13 | automated | `./scripts/check-workflow-pins.sh`, `./scripts/tests/check-workflow-pins-test.sh` | 2 | exit 0 |

The round 1 independent verifier used its own ids. Mapping to this table: verifier C1 to C6 are C1 to C6 here; verifier C7 (`imagetools inspect`) is the Pins and Trigger tables; verifier C8 and C9 (amd64 build, in-image `--require-patched`) are C7; verifier C10 (application startup) is the Runtime evidence bullet; verifier C11 (arm64 `release` files) is C8; verifier C12 (arm64 build and in-image check, not run) is C9; verifier C13 (compose and Dockerfile audit) is the Pins section. Acceptance criterion 1 stays blocked on C9 (verifier C12).

## Not in this change

The CodeQL job keeps `-PcodeqlJavaRelease=26`: CodeQL CLI v2.27.6, the latest release on 2026-12-08, lists Java 7 to 26 (Java 27 support is merged in `github/codeql` but not released). Tracked in [#541](https://github.com/stevdrey/dokene/issues/541).
