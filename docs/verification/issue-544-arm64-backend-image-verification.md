# Issue #544 Backend image on linux/arm64: verification record

Closes the verification gap the owner accepted for [#432](https://github.com/stevdrey/dokene/issues/432) (PR [#543](https://github.com/stevdrey/dokene/pull/543)): the arm64 backend image had not been built, and `--require-patched` had not run inside it. Tracked in [#544](https://github.com/stevdrey/dokene/issues/544). Earlier evidence: [issue 432 verification record](issue-432-official-fixed-temurin-images-verification.md). Rule: [security invariant 42](../security/security-invariants.md).

**Result:** on native linux/arm64 both build guards pass and the built image reports `PATCHED`, exit 0. The escalation in #544 (restore `-XX:-UseBASE64Intrinsics`, reopen #432) does not apply.

This record is sanitized. It holds no exploit input and no credential.

## Environment

- **Run:** 2026-12-14, GitHub Actions run [49228021559](https://github.com/stevdrey/dokene/actions/runs/49228021559), attempt 1, one job per source commit below.
- **Host:** GitHub-hosted runner `ubuntu-24.04-arm` (image version `20261207.207.1`). `uname -m` is `aarch64` and no QEMU `binfmt_misc` handler is registered, so nothing ran under emulation.
- **Docker:** server 28.0.4 linux/arm64, buildx 0.39.1. The containerd image store was switched on for this ephemeral runner, because the classic store reports no index or manifest digest.
- **Workflow:** [`.github/workflows/issue-544-arm64-evidence.yml`](https://github.com/stevdrey/dokene/blob/2ae85a89a68cbed08d542d34ba099650910ffc25/.github/workflows/issue-544-arm64-evidence.yml) at commit `2ae85a89a68cbed08d542d34ba099650910ffc25` of PR [#561](https://github.com/stevdrey/dokene/pull/561) (kept reachable by `refs/pull/561/head`), with `contents: read` only. It was a one-off and is not part of the merged change. GitHub deletes run logs after the retention period; the values below are the lasting record.

## Source

| | PR #543 merge commit | `main` on 2026-12-14 |
| --- | --- | --- |
| Commit | `71ba693d319b166031c1c88a7b5f64ec70058b06` | `e6068fcd30bba0175cfbf2f8eae396727e709ff8` |
| Tree | `06028178beae514f0ce237e869d6728c2b1ae56e` | `ae6eef665c9cbdb0d7a9350faa1ef451b1dc7ff2` |
| `backend/` tree | `949f898e30d3bb7b120dcc6b3b432751677abb2b` | `8b8c6499c9797826acde8cc04955b7359ef0aa62` |
| `infra/docker/backend/` tree | `2eb2836afeb6ddddc9068b7e89843f9d3014b985` | `2eb2836afeb6ddddc9068b7e89843f9d3014b985` |

The first commit is the one #544 names. The second shows that the later backend changes do not alter the result. Both use the same Dockerfile, guard and base image pins; the runtime stage pins `27-jre` at `sha256:3c6bf5a5c6d9365435904811c1909a6e34a6a10e9244a77443eebc9291d4f0c7`.

## Image digests

Built with `docker build --no-cache --platform linux/arm64 -f infra/docker/backend/Dockerfile --build-context entrypoint=infra/docker/backend backend`. The digests were read from `docker image save`, and the SHA-256 of each of the three blobs was recomputed and matched. The index digest equals `docker image inspect --format '{{.Id}}'`.

| Identity | `71ba693d` | `e6068fcd` |
| --- | --- | --- |
| Image index (`application/vnd.oci.image.index.v1+json`) | `sha256:eb12ed46226b2eff3a1b87d35d04744d72a70c4add3f4ea3e26db4744e73da2c` | `sha256:845c4dc23a70d7fae5a5e11ba78f12d609f5f81213bff6cab5bc1ac9ea7f82fb` |
| linux/arm64 image manifest | `sha256:0c58cc32f0bfc95717b69d785548e083313608fa23877f1d1ae6664444801a46` | `sha256:a3e1d0c7c0ddb5070aceb87fb83e2e346dc9bde4cc974eaddd061ffdbb4f6565` |
| linux/arm64 image config (`os` `linux`, `architecture` `arm64`) | `sha256:cd4898c61c2486a753eb81d161daa40ebc70e4ce3af530da78772ee490fb1ff4` | `sha256:8a0459b2583a28a4d15c81107156a2e30ece2e3fc47d4ed20689d073a64889e8` |

The images were not pushed to a registry and were discarded with the runner. A rebuild gives other digests, because the build is not bit-for-bit reproducible.

## Runtime evidence

`scripts/check-java4shell-runtime.sh --require-patched` of the same commit, mounted read-only into containers without network. The results are identical for both commits.

| Runtime | JVM build | `arch` | `UseBASE64Intrinsics` | Script status | Exit |
| --- | --- | --- | --- | --- | --- |
| Backend image, default environment | Temurin `27.0.1.1+4` | `aarch64` | `true` | `PATCHED` | 0 |
| Backend image, `JAVA_TOOL_OPTIONS` emptied | Temurin `27.0.1.1+4` | `aarch64` | `true` | `PATCHED` | 0 |
| Build stage image, pinned `27-jdk` (`sha256:efb718e704212897cae823d91ac5cc9ce4597419c39449299faee2eadbc8294a`) | Temurin `27.0.1.1+4` | `aarch64` | `true` | `PATCHED` | 0 |
| Negative control, unfixed `27-jre` (`sha256:acfb350b50e707addf3dcbb47f7052d1882d1e5f1670ce838a9c7838d82d4fe5`) | Temurin `27.0.1.0.2+1` | `aarch64` | `true` | `VULNERABLE` | 1 |

- In both builds the guard step of each stage logged `Java4Shell guard: JVM 27.0.1.1+4 is a fixed build (27.0.1.1 or later)`.
- `infra/docker/backend/java4shell-guard.sh` refused the unfixed arm64 JRE of the negative control (`older than 27.0.1.1`, exit 1).
- `/opt/java/openjdk/release` in the built image reads `IMPLEMENTOR_VERSION="Temurin-27.0.1.1+4"`, `OS_ARCH="aarch64"`.

## Checks

| Id | Kind | Check | Result |
| --- | --- | --- | --- |
| C1 | live | `docker build --no-cache --platform linux/arm64` from `71ba693d` and from `e6068fcd` | built; both guards passed in each |
| C2 | live | `--require-patched` in each built image, default environment and emptied `JAVA_TOOL_OPTIONS` | `PATCHED`, exit 0 in all four |
| C3 | live | `--require-patched` in the pinned `27-jdk` image on arm64 | `PATCHED`, exit 0 |
| C4 | live | guard and `--require-patched` against an unfixed arm64 `27-jre` | both refused it, exit 1 |

## Limits

- This is a one-off run. No workflow builds linux/arm64, so the reviewer steps of [build-input-pinning.md](../security/build-input-pinning.md) still apply to a digest bump.
- The application was not started on arm64. The checks cover the JVM, not application behavior.
- `PATCHED` follows from the JVM version, as the script defines it. The flaw itself was not exercised.
