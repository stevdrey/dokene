# Issue #530: PMD and CPD pilot

PMD and CPD run on the backend as an **advisory** check. Findings never fail anything; a report that could not be
produced does. This page holds the commands, the settings, the measured baseline and the limits, as input for the
enforcement decision of issue [#537](https://github.com/stevdrey/dokene/issues/537). It changes no existing Java code:
the legacy findings below stay as they are.

## Commands

From the repository root, with JDK 27 and Node.js 22 or later. People, Codex and Claude Code use the same command:

```bash
node scripts/java-quality.mjs --base origin/main
```

It runs `pmdMain`, `pmdTest` and `cpdMain`, prints a summary, and writes `report.md` and `report.json` to
`backend/build/reports/java-quality/`. The candidate is the worktree, with uncommitted and untracked files; the report
names its base, head and tree in the same form as `verification-verdict.mjs --identity`. `--normalized` adds the
experiment with normalized identifiers.

| Exit | Meaning |
| --- | --- |
| 0 | Every report is complete, with or without findings. |
| 1 | A report is missing or partial, or the worktree changed during the run. The summary says `INCOMPLETE`. |
| 2 | Wrong option, unknown base ref, or another Git error. No report is written. |

The raw reports, without a base (from `backend/`): `./gradlew qualityReports`. The tests, with the control sources:
`node --test scripts/tests/java-quality.test.mjs`.

`./gradlew check` now runs `pmdMain` and `pmdTest` too, without failing on findings. `./gradlew test`, which CI and the
image build rely on, is unchanged.

## What is reported

- **PMD:** findings in changed files. Those on a changed line come first. The others are kept, because deleting an
  assertion or the last call of a private method leaves its finding on a line that did not change.
- **CPD:** duplicates of which at least one side touches a changed line, with every side listed as `changed` or
  `unchanged`. CPD always reads all of `backend/src/main/java`, and a report that lacks one of the candidate's files is
  partial. Test code is not scanned for duplicates.
- **Moved files** count as new, for both tools: a class moved into production can duplicate code there without an edit.
- **Generated code** is excluded by scope: annotation processors write to `backend/build/`, which neither tool reads.
  The repository holds no generated Java under `backend/src`.

CI runs the same command in `.github/workflows/java-quality.yml` on the pull request's head commit, against the merge
base with its base commit, with the summary on the run page and the reports as an artifact named after the head commit.
It is not a required check. A red run means that a control source or a report failed, never that a finding exists.

## Versions and settings

PMD 7.30.0 (2026-11-27), whose default Java version is 27, on Gradle 9.9.4 and Temurin 27.0.1.1+4. The `pmd` plugin of
Gradle runs PMD; CPD has no Gradle plugin of its own and runs through PMD's command line at the same version.

| Rule | Production | Tests |
| --- | --- | --- |
| `UnusedPrivateMethod` | yes | yes |
| `UnusedPrivateField` | yes | yes |
| `UnitTestShouldIncludeAssert` | no | yes |
| `PrivateStaticServiceHelper`, added by [issue #531](issue-531-static-helper-rule.md) | yes | no |

PMD accepts calls named `assert*`, `check*`, `verify*`, `fail` and `failWith` as assertions. The ruleset adds `andExpect`,
`andExpectAll`, `expectAuditedProblem` and `expectEmpty`. Name a new assertion helper `assert…` and it needs no entry.

## Baseline

Measured on `eed0ca0b` on 2026-12-28, before `PrivateStaticServiceHelper` was added: 579 production and 362 test files.

| Report | Findings | Assessment |
| --- | --- | --- |
| `pmdMain` | 2 `UnusedPrivateMethod` | Both real: an unused overload of `formatAllowedContext` and `deriveIneligibilityReason`, in `DefaultAiActionGate`. |
| `pmdTest` | 5 `UnusedPrivateField` | Four are deliberate, in an ArchUnit fixture; one is in `DraftJsonSchemaTest`. |
| `pmdTest` | 22 `UnitTestShouldIncludeAssert` | Down from 115 before `andExpect` and the helpers were listed. Those read are assertions in nested lambdas, helpers with another name (`refused`, `refusal`), or tests that pass when nothing is thrown. |
| `cpdMain` | 17 duplicates | The largest has 710 tokens, within `OpenAiResponsesApiAdapter`. |

`UnusedLocalVariable` was tried and left out: 6 of its 7 findings were in production code, and those looked at were
unused bindings in exhaustive `switch` patterns.

CPD by minimum token count. The pilot starts at 100:

| Minimum tokens | Duplicates | With identifiers normalized |
| --- | --- | --- |
| 50 | 115 | 372 |
| 75 | 45 | 127 |
| **100** | **17** | **54** |
| 150 | 8 | 16 |

Normalizing identifiers triples the count at 100 tokens. Much of the addition is constructors and field lists of the
same shape, so it stays a separate, optional report.

Local time, one run each: about 41 s in a fresh worktree with a warm dependency cache, most of it compilation; 10 s
after editing one production and one test file; under 6 s with nothing to redo. CPD itself takes under 1 s.

## Controls

The sources in `backend/config/quality-fixtures/` are analyzed with the same rules and settings, and never compiled.

| Control | Expected and observed |
| --- | --- |
| New copy of an unchanged file | Reported, with the original marked `unchanged` |
| Same duplicate, neither side changed | Not reported |
| Copy with every identifier renamed | Not reported; matched only when identifiers are normalized |
| Copy shorter than the minimum | Not reported in either mode |
| Unused private method next to a used one | Only the unused one is reported |
| Test without an assertion | Reported |
| Direct assertion, `assert…` helper, MockMvc `andExpect` | Not reported |
| Irrelevant assertion (`assertThat(true).isTrue()`) | **Not reported**: it passes assertion presence |
| Assertion in a lambda inside a lambda | Reported: known false positive of PMD 7.30.0 |
| Helper that asserts under another name | Reported: known false positive |

A throwaway worktree was also changed by hand and checked with the command above:

| Change | Result |
| --- | --- |
| Copy `DraftJsonSchema` under a new name | Exit 0; the 2173 token duplicate is listed with the original `unchanged` |
| Delete the only `andExpect` of a `MembershipControllerTest` test | Exit 0; the test is reported as `changed file, line not changed` |
| Add a class that does not compile | Exit 1, `INCOMPLETE`; both PMD reports `missing`, CPD still complete |
| Unknown base ref | Exit 2, no report |

A file with a syntax error among the control sources shows why the script reads the reports and not only exit codes: the
Gradle task `pmdFixturesMain` succeeds and records an `<error>` in its XML, which the script turns into `partial`. CPD
only stops at text it cannot split into tokens; its task then fails and the script reports `missing`.

## Limitations

- Assertion presence says nothing about effectiveness. Telling an irrelevant assertion from a useful one is the work of
  issues [#533](https://github.com/stevdrey/dokene/issues/533) and [#534](https://github.com/stevdrey/dokene/issues/534).
- PMD needs compiled classes to resolve types, so code that does not compile has no PMD report.
- A finding in a changed file may be older than the change. The report does not compare against a run on the base.
- A finding that a change causes in a file it does not touch is counted in the whole tree only.
- CPD without normalization misses renamed copies, and any copy under 100 tokens.
- The OWASP Dependency-Check workflow now also sees the libraries of PMD and CPD. They are build tools and are not part of
  the application. Two parts of PMD's command line that `cpd` does not use are excluded: the graphical designer with its
  JavaFX libraries, and the progress bar with JLine 3.29.0. The latter failed that workflow for CVE-2026-56740 and
  CVE-2026-56741. Both are defects of JLine's Telnet module, which PMD does not bring in, but dropping an unused library
  is better than a suppression.
