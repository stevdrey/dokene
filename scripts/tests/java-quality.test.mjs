// ABOUTME: Tests scripts/java-quality.mjs: changed lines, report parsing, missing reports, and the control sources.
// ABOUTME: Run with `node --test scripts/tests/java-quality.test.mjs`; the control sources need a JDK 27 and Gradle.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { before, describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { candidateIdentity } from '../../.agents/scripts/verification-verdict.mjs';
import {
  changedLines, parseChangedLines, parseCpd, parsePmd, readReport, relevantClusters, relevantFindings, renderMarkdown,
  touches,
} from '../java-quality.mjs';

// Git exports these to hooks. An inherited GIT_DIR would point the scratch repository's commands, and the code under test,
// at the developer's own repository.
for (const name of Object.keys(process.env)) {
  if (name.startsWith('GIT_')) delete process.env[name];
}

const BACKEND = fileURLToPath(new URL('../../backend/', import.meta.url));
const STATIC_HELPER = 'PrivateStaticServiceHelper';
const EVERY_LINE = [{ start: 1, end: 10_000 }];

const pmdXml = body => `<?xml version="1.0"?>\n<pmd xmlns="x" version="7">${body}</pmd>\n`;
const cpdXml = body => `<?xml version="1.0"?><pmd-cpd version="1">${body}</pmd-cpd>\n`;
const VIOLATION = '<violation beginline="4" endline="4" rule="R">\nUse List&lt;A&gt; &amp; B\n</violation>';

describe('changed lines', () => {
  test('ranges, deletions and header-like content are read from the hunk counts', () => {
    const changed = parseChangedLines([
      'diff --git a/A.java b/A.java', '--- a/A.java', '+++ b/A.java',
      '@@ -3 +3,2 @@', '-old', '+++ b/Fake.java', '+@@ -1 +1 @@',
      '@@ -10,2 +10,0 @@ void x() {', '-gone', '-gone',
      'diff --git a/B.java b/B.java', '--- a/B.java', '+++ /dev/null', '@@ -1 +0,0 @@', '-gone',
      '\\ No newline at end of file',
      'diff --git a/C D.java b/C D.java', '--- /dev/null', '+++ b/C D.java\t', '@@ -0,0 +1 @@', '+new', '',
    ].join('\n'));
    assert.deepEqual([...changed], [
      ['A.java', [{ start: 3, end: 4 }, { start: 10, end: 11, gap: true }]],
      ['C D.java', [{ start: 1, end: 1 }]],
    ]);
  });

  test('context lines in a hunk are not changes and do not hide the next file', () => {
    const changed = parseChangedLines([
      '--- a/A.java', '+++ b/A.java', '@@ -1,7 +1,7 @@', ' one', '-two', '+TWO', ' three', '-four', ' five', '', '+new', ' six',
      '--- a/B.java', '+++ b/B.java', '@@ -1 +1,2 @@', ' a', '+b', '',
    ].join('\n'));
    assert.deepEqual([...changed], [
      ['A.java', [{ start: 2, end: 2 }, { start: 3, end: 4, gap: true }, { start: 6, end: 6 }]],
      ['B.java', [{ start: 2, end: 2 }]],
    ]);
  });

  test('a deletion touches a block only when the block spans it', () => {
    const gap = [{ start: 10, end: 11, gap: true }];
    assert.equal(touches(gap, 5, 11), true);
    assert.equal(touches(gap, 5, 10), false);
    assert.equal(touches(gap, 11, 20), false);
    assert.equal(touches([{ start: 4, end: 6 }], 6, 9), true);
    assert.equal(touches([{ start: 4, end: 6 }], 7, 9), false);
    assert.equal(touches(undefined, 1, 9), false);
  });

  test('uncommitted, untracked and moved files of the candidate count, whatever the Git settings', t => {
    const root = mkdtempSync(join(tmpdir(), 'java-quality-'));
    t.after(() => rmSync(root, { recursive: true, force: true }));
    const git = (...args) => {
      const result = spawnSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.invalid', '-c',
        'commit.gpgsign=false', ...args], { cwd: root, encoding: 'utf8' });
      assert.equal(result.status, 0, result.stderr);
    };
    const file = name => join(root, 'backend', name);
    git('init', '-q', '-b', 'main');
    // Merges nearby hunks around context lines, which once hid every later file of the diff.
    git('config', 'diff.interHunkContext', '20');
    git('config', 'diff.noprefix', 'true');
    mkdirSync(join(root, 'backend'));
    writeFileSync(file('Edited.java'), 'a\nb\nc\nd\n');
    writeFileSync(file('Same.java'), 'a\n');
    writeFileSync(file('Old.java'), 'one\ntwo\nthree\nfour\n');
    git('add', '.');
    git('commit', '-qm', 'base');
    git('checkout', '-qb', 'change');
    writeFileSync(file('Edited.java'), 'a\nB\nc\nD\n');
    writeFileSync(file('Nul.java'), 'x\0\n');
    writeFileSync(file('Untracked.java'), 'x\ny\n');
    renameSync(file('Old.java'), file('Moved.java'));

    const { base, tree } = candidateIdentity(root, 'main');
    t.after(() => { delete process.env.GIT_DIFF_OPTS; });
    // Git lets this variable override --unified=0.
    process.env.GIT_DIFF_OPTS = '--unified=20';
    assert.deepEqual(Object.fromEntries(changedLines(root, base, tree)), {
      'backend/Edited.java': [{ start: 2, end: 2 }, { start: 4, end: 4 }],
      'backend/Moved.java': [{ start: 1, end: 4 }],
      'backend/Nul.java': [{ start: 1, end: 1 }],
      'backend/Untracked.java': [{ start: 1, end: 2 }],
    });
  });
});

describe('reports', () => {
  const context = { changed: new Map(), productionFiles: ['A.java'], toPath: path => path };
  const PMD = { task: 'pmdMain', kind: 'pmd' };
  const CPD = { task: 'cpdMain', kind: 'cpd' };

  test('a clean report is complete', () => {
    assert.equal(readReport(PMD, 0, () => pmdXml(''), context).status, 'complete');
    assert.equal(readReport(CPD, 0, () => cpdXml('<file path="A.java"/>'), context).status, 'complete');
  });

  test('a failed task is missing even when an old report is on disk', () => {
    for (const status of [1, null]) {
      const report = readReport(PMD, status, () => assert.fail('an old report was read'), context);
      assert.equal(report.status, 'missing');
      assert.equal(report.total, undefined);
    }
  });

  test('an absent, empty, truncated or foreign report is missing', () => {
    const absent = () => { throw new Error('ENOENT'); };
    for (const read of [absent, () => '', () => pmdXml(VIOLATION).slice(0, -8), () => cpdXml('')]) {
      assert.equal(readReport(PMD, 0, read, context).status, 'missing');
    }
  });

  test('a file that was not analyzed makes the report partial', () => {
    const pmd = readReport(PMD, 0, () => pmdXml('<error filename="A.java" msg="ParseException"/>'), context);
    assert.equal(pmd.status, 'partial');
    assert.match(pmd.problems[0], /A\.java: ParseException/);
    const cpd = readReport(CPD, 0, () => cpdXml('<file path="B.java"/>'), context);
    assert.equal(cpd.status, 'partial');
    assert.match(cpd.problems[0], /not read by CPD: A\.java/);
  });

  test('messages are decoded, and CDATA code never reads as elements', () => {
    assert.deepEqual(parsePmd(pmdXml(`<file name="A.java">${VIOLATION}</file>`)).findings,
      [{ path: 'A.java', line: 4, endLine: 4, rule: 'R', message: 'Use List<A> & B' }]);
    const cluster = '<duplication lines="2" tokens="9"><file line="1" endline="2" path="A.java"/>'
      + '<codefragment><![CDATA[<file line="7" endline="8" path="Fake.java"/>]]></codefragment></duplication>';
    assert.deepEqual(parseCpd(cpdXml(cluster)).clusters,
      [{ tokens: 9, lines: 2, occurrences: [{ path: 'A.java', line: 1, endLine: 2 }] }]);
  });

  test('a finding off the changed lines of a changed file is kept and marked', () => {
    const finding = { path: 'A.java', line: 4, endLine: 4, rule: 'R', message: 'm' };
    const changed = new Map([['A.java', [{ start: 6, end: 7, gap: true }]]]);
    assert.deepEqual(relevantFindings([finding, { ...finding, path: 'B.java' }], changed),
      [{ ...finding, onChangedLine: false }]);
  });

  test('the summary says that it is incomplete', () => {
    const candidate = { base: 'b', head: 'h', tree: 't' };
    const missing = readReport(PMD, 1, () => '', context);
    const markdown = renderMarkdown({ complete: false, baseRef: 'main', candidate, problems: [], reports: [missing] });
    assert.match(markdown, /\*\*INCOMPLETE\.\*\*/);
    assert.match(markdown, /\| pmdMain \| missing \| unknown \| unknown \|/);
  });
});

describe('control sources', () => {
  const reports = {};
  before(() => {
    const gradle = spawnSync(join(BACKEND, 'gradlew'), ['-p', BACKEND, '--quiet', 'qualityFixtureReports'],
      { encoding: 'utf8' });
    assert.equal(gradle.status, 0, gradle.stderr);
    const read = file => readFileSync(join(BACKEND, 'build/reports', file), 'utf8');
    const toName = path => basename(path, '.java');
    reports.main = parsePmd(read('pmd/fixtures-main.xml'), toName);
    reports.test = parsePmd(read('pmd/fixtures-test.xml'), toName);
    reports.cpd = parseCpd(read('cpd/cpdFixtures.xml'), toName);
    reports.normalized = parseCpd(read('cpd/cpdFixturesNormalized.xml'), toName);
  });

  const names = cluster => cluster.occurrences.map(occurrence => occurrence.path).sort();

  test('a new copy is reported together with its unchanged original', () => {
    const [cluster, ...others] = relevantClusters(reports.cpd.clusters, new Map([['ChangedCopy', EVERY_LINE]]));
    assert.deepEqual(others, []);
    assert.deepEqual(Object.fromEntries(cluster.occurrences.map(({ path, changed }) => [path, changed])),
      { ChangedCopy: true, UnchangedOriginal: false });
  });

  test('a duplicate that the change does not touch is not reported', () => {
    assert.deepEqual(relevantClusters(reports.cpd.clusters, new Map([['ShortNearMiss', EVERY_LINE]])), []);
  });

  test('near misses are read but not matched; only the renamed one matches normalized', () => {
    assert.ok(['RenamedNearMiss', 'ShortNearMiss'].every(name => reports.cpd.files.includes(name)));
    assert.deepEqual(reports.cpd.clusters.map(names), [['ChangedCopy', 'UnchangedOriginal']]);
    assert.deepEqual([...new Set(reports.normalized.clusters.flatMap(names))].sort(),
      ['ChangedCopy', 'RenamedNearMiss', 'UnchangedOriginal']);
  });

  test('only the uncalled private method is reported', () => {
    assert.deepEqual(reports.main.errors, []);
    assert.deepEqual(reports.main.findings.filter(({ path }) => path === 'UnusedPrivateMethod')
      .map(({ rule, message }) => [rule, message]),
      [['UnusedPrivateMethod', "Avoid unused private methods such as 'unused()'."]]);
  });

  /** The private static methods declared in a control source, as `{ line, signature }`. */
  const staticHelpers = file => readFileSync(join(BACKEND, 'config/quality-fixtures/main', `${file}.java`), 'utf8')
    .split('\n').flatMap((text, index) => {
      const signature = /^ +private static [\w<>]+ (\w+\([^)]*\)) \{/.exec(text)?.[1];
      return signature ? [{ line: index + 1, signature }] : [];
    });

  test('private static helpers of services: every control is reported or kept as its name says', () => {
    // These overloads share the name of a reported one, but are used in a static context.
    const keptOverloads = ['reportedOverload(String value)', 'reportedOverloadedReference(Boolean value)'];
    for (const file of ['application/StaticHelpers', 'application/UnresolvedHelpers',
      'application/UnknownSupertype', 'application/ValueRecord', 'AnnotatedService', 'NotAService']) {
      const helpers = staticHelpers(file);
      assert.ok(helpers.length > 0, file);
      assert.ok(helpers.every(({ signature }) => /^(reported|kept)/.test(signature)), file);
      const reported = reports.main.findings
        .filter(({ path, rule }) => path === basename(file) && rule === STATIC_HELPER).map(({ line }) => line);
      assert.deepEqual(helpers.filter(({ line }) => reported.includes(line)).map(({ signature }) => signature),
        helpers.map(({ signature }) => signature)
          .filter(signature => signature.startsWith('reported') && !keptOverloads.includes(signature)), file);
      assert.equal(reported.length, helpers.filter(({ line }) => reported.includes(line)).length, file);
    }
  });

  test('older static helpers are left out of an unrelated change and marked in a changed file', () => {
    const helpers = reports.main.findings.filter(({ rule }) => rule === STATIC_HELPER);
    const [first, ...others] = helpers.filter(({ path }) => path === 'StaticHelpers');
    assert.ok(others.length > 0 && helpers.some(({ path }) => path !== 'StaticHelpers'));
    assert.deepEqual(relevantFindings(helpers, new Map([['NotAService', EVERY_LINE]])), []);
    const relevant = relevantFindings(helpers, new Map([['StaticHelpers', [{ start: first.line, end: first.line }]]]));
    assert.deepEqual(relevant, [{ ...first, onChangedLine: true },
      ...others.map(finding => ({ ...finding, onChangedLine: false }))]);
  });

  test('assertion presence: controls, the irrelevant assertion, and the known false positives', () => {
    const lines = readFileSync(join(BACKEND, 'config/quality-fixtures/test/AssertionPresence.java'), 'utf8').split('\n');
    assert.deepEqual(reports.test.errors, []);
    assert.deepEqual(reports.test.findings.map(({ rule, line }) => [rule, /void (\w+)/.exec(lines[line - 1])[1]]), [
      ['UnitTestShouldIncludeAssert', 'noAssertion'],
      ['UnitTestShouldIncludeAssert', 'assertionInANestedLambda'],
      ['UnitTestShouldIncludeAssert', 'assertionInAnUnrecognizedHelper'],
    ]);
  });
});
