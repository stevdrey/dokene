# Epic #305 security remediation: closure record

Status: closure record for epic [#305](https://github.com/stevdrey/dokene/issues/305), which tracked the findings of the [security audit of 2026-11-02](../security/security-audit-2026-11-02.md) (audited tree `c4b62d1`) and the later Java4Shell advisory ([#429](https://github.com/stevdrey/dokene/issues/429)).

This record is sanitized, in line with the disclosure policy in `SECURITY.md`. It holds no exploit input, no credential and no evidence beyond what the linked verification records already publish. The severities are the audit's. This record does not re-rate them, and it does not claim that no other defect exists.

## Scope

- **Integrated candidate:** `main` at `57cd66ed` (2026-12-08), the merge of PR #539. Every remediation PR below is an ancestor of it.
- **In scope:** the 5 Medium and 14 Low findings, the 11 informational observations, the extra findings filed during remediation (#325 to #331, #401), and #429.
- **Out of scope:** [#527](https://github.com/stevdrey/dokene/issues/527) (embedded Tomcat advisories, reported on 2026-12-06 by a dependency scan). It did not come from this audit and is tracked on its own.

## Findings and their fixes

This record does not repeat the reconciliation of each finding against the audit and the code of its time: each issue and its verification record carry it. Each issue below is closed as completed, and its PR is merged into `main`.

| Finding | Issue | PR | Verification record |
| --- | --- | --- | --- |
| M1 Webhook resource use | [#306](https://github.com/stevdrey/dokene/issues/306) | #341 | [issue-306](issue-306-webhook-resource-bounds-verification.md) |
| M2 Anonymous session creation | [#311](https://github.com/stevdrey/dokene/issues/311) | #380 | [issue-311](issue-311-anonymous-session-creation-verification.md) |
| M3 IdP logout and absolute session lifetime | [#307](https://github.com/stevdrey/dokene/issues/307) | #344 | [issue-307](issue-307-session-revocation-verification.md) |
| M4 Migration credential separation | [#308](https://github.com/stevdrey/dokene/issues/308) | #345 | [issue-308](issue-308-migration-credential-separation-verification.md) |
| M5 GitHub Actions pinning | [#309](https://github.com/stevdrey/dokene/issues/309) | #369 | [issue-309](issue-309-github-actions-pinning-verification.md) |
| L1 Denial-audit amplification | [#310](https://github.com/stevdrey/dokene/issues/310) | #413 | [issue-310](issue-310-denial-audit-bound-verification.md) |
| L2 Membership invitation and reactivation | [#317](https://github.com/stevdrey/dokene/issues/317) | #355 (with the commits of #356) | [issue-317](issue-317-membership-invitation-acceptance-verification.md) |
| L3 Workspace provisioning | [#312](https://github.com/stevdrey/dokene/issues/312), [#414](https://github.com/stevdrey/dokene/issues/414) | #424, #421 | [issue-312](issue-312-provisioning-quota-verification.md) |
| L4 Maintenance functions | [#313](https://github.com/stevdrey/dokene/issues/313) | #351 | [issue-313](issue-313-maintenance-function-capabilities-verification.md) |
| L5 Membership privileges | [#315](https://github.com/stevdrey/dokene/issues/315) | #353 | [issue-315](issue-315-runtime-membership-privileges-verification.md) |
| L6 Signing-key retirement | [#324](https://github.com/stevdrey/dokene/issues/324) | #363 | [issue-324](issue-324-signing-key-retirement-verification.md) |
| L7 OAuth redirect origin | [#318](https://github.com/stevdrey/dokene/issues/318) | #406 | [issue-318](issue-318-redirect-origin-verification.md) |
| L8 Forwarded headers | [#320](https://github.com/stevdrey/dokene/issues/320) | #402 | [issue-320](issue-320-forwarded-headers-verification.md) |
| L9 Identity-provider configuration | [#314](https://github.com/stevdrey/dokene/issues/314) | #368 | [issue-314](issue-314-identity-provider-hardening-verification.md) |
| L10 OpenAI output bound | [#316](https://github.com/stevdrey/dokene/issues/316) | #347 | [issue-316](issue-316-openai-output-token-ceiling-verification.md) |
| L11 OpenAI endpoint validation | [#322](https://github.com/stevdrey/dokene/issues/322) | #362 | [issue-322](issue-322-openai-endpoint-validation-verification.md) |
| L12 Administrative provider calls | [#321](https://github.com/stevdrey/dokene/issues/321) | #358 | [issue-321](issue-321-admin-provider-call-limits-verification.md) |
| L13 Build inputs (partly fixed, rest accepted below) | [#323](https://github.com/stevdrey/dokene/issues/323) | #392 | [issue-323](issue-323-build-input-pinning-verification.md) |
| L14 Database and identity containers | [#319](https://github.com/stevdrey/dokene/issues/319) | #385 | [issue-319](issue-319-container-hardening-verification.md) |
| Membership change authority | [#325](https://github.com/stevdrey/dokene/issues/325) | #364 | [issue-325](issue-325-membership-change-authority-verification.md) |
| Template parameter safety | [#326](https://github.com/stevdrey/dokene/issues/326) | #365 | [issue-326](issue-326-rendered-template-safety-verification.md) |
| Credentials in process arguments | [#327](https://github.com/stevdrey/dokene/issues/327) | #400 | [issue-327](issue-327-credential-process-arguments-verification.md) |
| Session values in evidence scripts | [#401](https://github.com/stevdrey/dokene/issues/401) | #407 | [issue-401](issue-401-evidence-scripts-curl-arguments-verification.md) |
| Temporary files in resilience verification | [#328](https://github.com/stevdrey/dokene/issues/328) | #425 | [issue-328](issue-328-private-temporary-files-verification.md) |
| Credentials in provider failure tests | [#329](https://github.com/stevdrey/dokene/issues/329) | #405 | [issue-329](issue-329-provider-test-credential-isolation-verification.md) |
| Proxy log redaction | [#330](https://github.com/stevdrey/dokene/issues/330) | #426 | [issue-330](issue-330-proxy-log-redaction-verification.md) |
| OIDC diagnostics redaction | [#331](https://github.com/stevdrey/dokene/issues/331) | #427 | [issue-331](issue-331-oidc-diagnostics-redaction-verification.md) |
| I3 Graph loopback host rule | [#428](https://github.com/stevdrey/dokene/issues/428) | #439 | [issue-428](issue-428-loopback-host-rule-verification.md) |
| Java4Shell (CVE-2026-114938) | [#429](https://github.com/stevdrey/dokene/issues/429) | #430 | [issue-429](issue-429-java4shell-verification.md) |

Each verification record holds that fix's tests, its negative and regression cases, and its sanitized evidence on the candidate revision of its PR. The decisions they changed are in ADRs 0003, 0005, 0006, 0007, 0008, 0016, 0022, 0024, 0025, 0027, 0028, 0030, 0031, 0032, 0033 and 0034, and the lasting rules are in the [security invariants](../security/security-invariants.md).

## Informational observations

Each observation now has a disposition in the [Informational table](../security/security-audit-2026-11-02.md#informational) of the audit, checked against `main` at `57cd66ed`:

- **Fixed:** I1 (#322) and I3 (#428).
- **Partly addressed, rest accepted:** I6. HSTS now follows the configured public origin (#318).
- **Accepted:** I2, I4, I5, I7, I8, I9, I10 and I11. Each row states why. I5 is guarded by `TenantScopeExemptPrefixCoverageTest`, added with this record: it fails the build when a production controller has a mapping that may resolve under an exempt prefix, including parameterized, wildcard and placeholder patterns.

No observation is presented there as a confirmed vulnerability.

### Reopen triggers for the accepted observations

Each acceptance holds under the assumptions its row states. Review the observation before the 2027-03-31 review date when its trigger occurs.

| # | Reopen when |
| --- | --- |
| I2 | AI output gains any authority to act without human approval, or the deterministic action gate, the approval step or a send guard is changed or bypassed; or prompt assembly stops escaping `<` and `>`. |
| I4 | The webhook verify response changes content type, loses `X-Content-Type-Options: nosniff`, is served through a path that adds HTML rendering, or the provider documents a challenge format that allows a stricter rule. |
| I5 | `TenantScopeExemptPrefixCoverageTest` fails, is changed to allow a route, or a prefix is added to or removed from `TenantScopedRequestMatcher`. |
| I6 | Session theft or session sprawl per identity is observed, a deployment needs a session-count policy, or the session store, cookie attributes or HSTS rule change. |
| I7 | Signature verification moves out of PostgreSQL or becomes reachable with attacker-controlled timing at a finer resolution, for example a function exposed directly to clients. |
| I8 | Any role used by the backend gains `TEMPORARY` or `CREATE` on the database, or a `SECURITY DEFINER` function is added with a different `search_path`. |
| I9 | The webhook inbox retention drops below 8 days, the provider retry window grows beyond the retention, or an out-of-order event can change state. |
| I10 | The backend runs more than one instance in a deployment, or a limiter's per-instance bound is relied on as a global limit. |
| I11 | Lockouts are used for abuse against real users, the deployment moves to a different identity provider policy, or a requirement asks for lockout without denial of service. |

## Integrated verification

Run on 2026-12-08 against the tree of `main` at `57cd66ed`, on Linux x86-64 with Temurin `27.0.1.1` and Docker 29.10.1.

| Check | Where | Result |
| --- | --- | --- |
| CodeQL (Java/Kotlin, JavaScript/TypeScript), Gitleaks, Trivy filesystem scan, image pins, workflow pins (Linux, macOS), Java4Shell runtime check, Keycloak realm settings, Keycloak BFF e2e diagnostics, BFF login helper, private temp, provider test double, operator journey helpers, dev-env smoke, backup and restore rehearsal | CI on the push of `57cd66ed` | 16 of 16 passed |
| `./gradlew check` (unit, integration with Testcontainers PostgreSQL, static checks) | local, `backend/` | Passed: 3993 tests in 288 classes, 0 failures, 0 skipped; `BUILD SUCCESSFUL` |
| `npm ci`, `npm test`, `npm run build` | local, `frontend/` | Passed: 55 test files, 1221 tests, production build |
| `scripts/tests/{check-image-pins,check-workflow-pins,bff-login,keycloak-realm-config,private-temp,verify-keycloak-bff-e2e,check-java4shell-runtime,provider-test-double}-test.sh` | local | 8 of 8 passed |
| `scripts/check-image-pins.sh`, `scripts/check-workflow-pins.sh` | local | Passed |
| `scripts/check-java4shell-runtime.sh` on the local JDK | local | `PATCHED` |

The backend and frontend CI workflows run only when their paths change, so the push of `57cd66ed` did not run them. The local runs above cover that tree. Later commits on `main`, from `64fcbece` (#538) onward, are not covered by this verification; the test added with this record runs in the PR's own CI.

Not covered here:

- **No deployed environment exists.** Only the local and QA environment does, so there is no production or staging evidence. A deployment must apply the deployment guidance of each ADR above, the edge contract included.
- **The dynamic evidence of each finding** (Compose stack, `psql`, browser) was recorded on the candidate of its own PR and was not replayed together on `57cd66ed`. The regression tests that those PRs added run in the backend suite above.
- **linux/arm64 images** were not built. That platform keeps the unfixed official JRE with `-XX:-UseBASE64Intrinsics` (#432).

## Accepted residual risks

Owner: the repository maintainer (`stevdrey`). Review date: 2027-03-31, or earlier when a trigger below occurs. The maintainer confirmed both on 2026-12-08, in the review of PR #540. Every item stays documented where it is enforced.

| Risk | Where it is documented | Trigger to reopen |
| --- | --- | --- |
| Gradle dependencies are trusted on TLS and repository integrity alone, with no `verification-metadata.xml` (L13) | [build-input-pinning.md](../security/build-input-pinning.md#deferred) | An update tool can maintain the metadata file |
| `testcontainers/ryuk` is pulled by a tag the library chooses, on test runs only (L13) | [build-input-pinning.md](../security/build-input-pinning.md#deferred) | A way to keep a pin in step with Testcontainers |
| The scanner binaries of the Trivy and gitleaks actions are downloaded at run time (L13) | [build-input-pinning.md](../security/build-input-pinning.md#deferred) | The actions offer a verified or pinned download |
| The backend image ships a vendor-fixed JRE archive on amd64 instead of the official image, keeps the old JRE in a lower layer, and runs the unfixed official JRE with the mitigation flag on arm64 | [java4shell-cve-2026-114938.md](../security/java4shell-cve-2026-114938.md#residual-risk-and-follow-ups), [#432](https://github.com/stevdrey/dokene/issues/432) | Official `eclipse-temurin:27-*` images at 27.0.1.1 or later for both platforms; #432 does the bump |
| CodeQL compiles Java with `--release 26` | [java4shell-cve-2026-114938.md](../security/java4shell-cve-2026-114938.md#residual-risk-and-follow-ups) | CodeQL supports Java 27 |
| Residuals of the fixes themselves: per-instance in-memory budgets, the backend holding the signing key, the SPA local logout, edge slots held by slow uploads, among others | [threat-model.md](../security/threat-model.md), ADRs 0003 and 0007, each verification record | The trigger each one states |
| Informational observations I2, I4 to I11 | [audit Informational table](../security/security-audit-2026-11-02.md#informational) | The [reopen triggers](#reopen-triggers-for-the-accepted-observations) above |

[#432](https://github.com/stevdrey/dokene/issues/432) stays open as a follow-up outside this epic: it waits on a third-party release, and the mitigation it would retire is in force.

**Update (2026-12-09):** issue [#432](https://github.com/stevdrey/dokene/issues/432) (PR [#543](https://github.com/stevdrey/dokene/pull/543)) pinned the backend image to the official Java4Shell-fixed Temurin 27 images, whose linux/amd64 and linux/arm64 variants both hold `27.0.1.1+4`, and dropped the mitigation flag ([verification record](issue-432-official-fixed-temurin-images-verification.md)). That closes the backend image row above. The arm64 item under "Not covered here" stays open: the arm64 evidence is static (the pinned images' `release` files), the arm64 backend image was not built and `--require-patched` did not run inside it. The owner accepted that gap for #432, and [#544](https://github.com/stevdrey/dokene/issues/544) tracks the arm64 run. The CodeQL row is now tracked in [#541](https://github.com/stevdrey/dokene/issues/541). The rows above are left as accepted on 2026-12-08.

**Update (2026-12-14):** issue [#544](https://github.com/stevdrey/dokene/issues/544) built the backend image on a native linux/arm64 runner; both build guards passed and `--require-patched` reported `PATCHED` inside it ([verification record](issue-544-arm64-backend-image-verification.md)). That closes the arm64 item for the backend image. The Keycloak and frontend images were not part of that run. The [issue 323 record](issue-323-build-input-pinning-verification.md) built both on an arm64 host, with earlier Keycloak and nginx pins; no record states a linux/arm64 build with the current ones.
