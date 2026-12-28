#!/usr/bin/env node
// ABOUTME: Advisory PMD and CPD report for the backend, tied to a base ref and the exact candidate (issue 530).
// ABOUTME: Findings never fail it; a report that is missing, broken or partial always does (exit 1).

import { spawnSync } from 'node:child_process';
import { mkdirSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  DEFAULT_BASE_REF, UsageError, candidateIdentity, parseOptions, sameCandidate,
} from '../.agents/scripts/verification-verdict.mjs';

const USAGE = 'Usage: java-quality.mjs [--base <ref>] [--normalized]';
const PRODUCTION = 'backend/src/main/java/';
const OUTPUT = 'backend/build/reports/java-quality';

const REPORTS = [
  { task: 'pmdMain', kind: 'pmd', file: 'backend/build/reports/pmd/main.xml' },
  { task: 'pmdTest', kind: 'pmd', file: 'backend/build/reports/pmd/test.xml' },
  { task: 'cpdMain', kind: 'cpd', file: 'backend/build/reports/cpd/cpdMain.xml' },
];
const NORMALIZED = { task: 'cpdMainNormalized', kind: 'cpd', file: 'backend/build/reports/cpd/cpdMainNormalized.xml' };

function git(cwd, ...args) {
  const result = spawnSync('git', args, { cwd, encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 });
  if (result.error || result.status !== 0) {
    throw new Error(`git ${args[0]} failed: ${result.stderr?.trim() || result.error?.message}`);
  }
  return result.stdout;
}

/**
 * The lines a diff changes on the candidate side, by path. An added or modified range is `{ start, end }`. A pure
 * deletion leaves no line, so it is the gap `{ start: n, end: n + 1, gap: true }` between the lines around it.
 */
function parseChangedLines(diff) {
  const changed = new Map();
  let ranges;
  // The current hunk: lines left on each side, the next candidate line, and the run of changes being read.
  let oldLeft = 0;
  let newLeft = 0;
  let next = 0;
  let removed = 0;
  let added = 0;
  const endRun = () => {
    if (added > 0) ranges?.push({ start: next - added, end: next - 1 });
    else if (removed > 0) ranges?.push({ start: next - 1, end: next, gap: true });
    removed = 0;
    added = 0;
  };
  for (const line of diff.split('\n')) {
    if (oldLeft > 0 || newLeft > 0) {
      // Hunk content, bounded by the counts of its header: an added line may itself look like a header. Context lines
      // are not asked for, but Git's configuration and environment can add them.
      if (line.startsWith('\\')) continue;
      if (line.startsWith('-')) {
        removed++;
        oldLeft--;
      } else if (line.startsWith('+')) {
        added++;
        next++;
        newLeft--;
      } else {
        endRun();
        next++;
        oldLeft--;
        newLeft--;
      }
      if (oldLeft <= 0 && newLeft <= 0) endRun();
      continue;
    }
    if (line.startsWith('+++ ')) {
      // Git ends a path that contains a space with a tab.
      const path = line.slice(4).replace(/\t$/, '');
      ranges = path === '/dev/null' ? undefined : [];
      if (ranges) changed.set(path.replace(/^b\//, ''), ranges);
      continue;
    }
    const hunk = /^@@ -\d+(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/.exec(line);
    if (!hunk) continue;
    oldLeft = Number(hunk[1] ?? 1);
    newLeft = Number(hunk[3] ?? 1);
    // An empty candidate side is numbered by the line before it.
    next = newLeft === 0 ? Number(hunk[2]) + 1 : Number(hunk[2]);
  }
  return changed;
}

function changedLines(root, base, tree) {
  // Explicit options, so that the developer's Git configuration does not change paths, content or renames. A moved file
  // counts as new: moving a class into production can create a duplicate there without editing a line.
  return parseChangedLines(git(root, '-c', 'core.quotePath=false', 'diff', '--unified=0', '--inter-hunk-context=0',
    '--text', '--no-color', '--no-ext-diff', '--no-textconv', '--no-renames', '--src-prefix=a/', '--dst-prefix=b/',
    base, tree, '--', 'backend/'));
}

/** Whether lines first..last hold a changed line, or both sides of a deletion. */
function touches(ranges, first, last) {
  return (ranges ?? []).some(range => range.gap
    ? first <= range.start && last >= range.end
    : first <= range.end && last >= range.start);
}

const ENTITIES = { lt: '<', gt: '>', amp: '&', quot: '"', apos: "'" };

function decode(text) {
  return text.replace(/&(?:#x([0-9a-f]+)|#(\d+)|(\w+));/gi, (all, hex, decimal, name) => {
    if (name) return ENTITIES[name] ?? all;
    return String.fromCodePoint(hex ? parseInt(hex, 16) : Number(decimal));
  });
}

/**
 * The elements of a PMD or CPD report in order: `{ name, attributes, text }` for each opening tag and
 * `{ name, closing: true }` for each closing one. Only the XML these two tools write is supported.
 */
function xmlElements(xml, rootName) {
  const body = xml.replace(/<!\[CDATA\[[\s\S]*?\]\]>/g, '').trim();
  if (!new RegExp(`<${rootName}[\\s>]`).test(body) || !body.endsWith(`</${rootName}>`)) {
    throw new Error(`not a complete <${rootName}> report`);
  }
  return [...body.matchAll(/<(\/?)([\w-]+)((?:\s+[\w:.-]+\s*=\s*"[^"]*")*)\s*\/?>([^<]*)/g)].map(match => {
    if (match[1]) return { name: match[2], closing: true };
    const attributes = Object.fromEntries([...match[3].matchAll(/([\w:.-]+)\s*=\s*"([^"]*)"/g)]
      .map(([, name, value]) => [name, decode(value)]));
    return { name: match[2], attributes, text: decode(match[4]).trim() };
  });
}

function lineNumber(value) {
  const number = Number(value);
  if (!Number.isInteger(number) || number < 1) throw new Error(`invalid line number ${value}`);
  return number;
}

/** `{ findings, errors }`: an error is a file PMD could not analyze, which makes the report partial. */
function parsePmd(xml, toPath = path => path) {
  const findings = [];
  const errors = [];
  let path;
  for (const { name, closing, attributes, text } of xmlElements(xml, 'pmd')) {
    if (closing) continue;
    if (name === 'file') path = toPath(attributes.name);
    if (name === 'error' || name === 'configerror') {
      errors.push(`${attributes.filename ?? attributes.rule ?? 'unknown file'}: ${attributes.msg ?? 'unknown error'}`);
    }
    if (name === 'violation') {
      findings.push({
        path, line: lineNumber(attributes.beginline), endLine: lineNumber(attributes.endline),
        rule: attributes.rule, message: text,
      });
    }
  }
  return { findings, errors };
}

/** `{ clusters, files, errors }`: `files` are all files CPD read, whether or not they hold a duplicate. */
function parseCpd(xml, toPath = path => path) {
  const clusters = [];
  const files = [];
  const errors = [];
  let cluster;
  for (const { name, closing, attributes } of xmlElements(xml, 'pmd-cpd')) {
    if (closing) {
      if (name === 'duplication') cluster = undefined;
    } else if (name === 'duplication') {
      cluster = { tokens: Number(attributes.tokens), lines: Number(attributes.lines), occurrences: [] };
      clusters.push(cluster);
    } else if (name === 'file' && cluster) {
      cluster.occurrences.push({
        path: toPath(attributes.path), line: lineNumber(attributes.line), endLine: lineNumber(attributes.endline),
      });
    } else if (name === 'file') {
      files.push(toPath(attributes.path));
    } else if (name === 'error') {
      errors.push(`${attributes.filename ?? 'unknown file'}: ${attributes.msg ?? 'unknown error'}`);
    }
  }
  return { clusters, files, errors };
}

/**
 * The findings in changed files, each marked with whether it sits on a changed line. The others matter as well: a
 * change that deletes an assertion or the last call of a private method leaves its finding on an untouched line.
 */
function relevantFindings(findings, changed) {
  return findings.filter(finding => changed.has(finding.path)).map(finding => ({
    ...finding, onChangedLine: touches(changed.get(finding.path), finding.line, finding.endLine),
  }));
}

/** The clusters with a changed occurrence, complete: the unchanged occurrences are the originals to reuse. */
function relevantClusters(clusters, changed) {
  return clusters.map(cluster => ({
    ...cluster,
    occurrences: cluster.occurrences.map(occurrence => ({
      ...occurrence, changed: touches(changed.get(occurrence.path), occurrence.line, occurrence.endLine),
    })),
  })).filter(cluster => cluster.occurrences.some(occurrence => occurrence.changed));
}

/** One report with its status. `gradleStatus` is the exit code of its task, or null if it could not run. */
function readReport({ task, kind }, gradleStatus, read, context) {
  const problems = [];
  if (gradleStatus !== 0) {
    // Whatever is on disk may be from an earlier run, so it is not read.
    return { task, kind, status: 'missing', problems: [`Gradle task ${task} failed (exit ${gradleStatus})`] };
  }
  let parsed;
  try {
    parsed = (kind === 'pmd' ? parsePmd : parseCpd)(read(), context.toPath);
  } catch (error) {
    return { task, kind, status: 'missing', problems: [`no usable report: ${error.message}`] };
  }
  problems.push(...parsed.errors.map(error => `not analyzed: ${error}`));
  if (kind === 'pmd') {
    const relevant = relevantFindings(parsed.findings, context.changed);
    return { task, kind, status: problems.length ? 'partial' : 'complete', problems, total: parsed.findings.length, relevant };
  }
  const seen = new Set(parsed.files);
  problems.push(...context.productionFiles.filter(path => !seen.has(path)).map(path => `not read by CPD: ${path}`));
  const relevant = relevantClusters(parsed.clusters, context.changed);
  return { task, kind, status: problems.length ? 'partial' : 'complete', problems, total: parsed.clusters.length, relevant };
}

const code = text => `\`${String(text).replace(/[`\r\n]/g, ' ')}\``;
const plain = text => String(text).replace(/[\r\n]+/g, ' ').replace(/[\\`*_[\]<>|]/g, '\\$&');

function renderMarkdown(result) {
  const lines = [
    '# Java quality report (advisory)', '',
    result.complete
      ? '**Complete.** Findings are advisory and do not fail this check.'
      : '**INCOMPLETE.** At least one report is missing or partial, so an empty section below proves nothing.', '',
    `- Base: ${code(result.candidate.base)} (merge base with ${code(result.baseRef)})`,
    `- Head: ${code(result.candidate.head)}`,
    `- Candidate tree: ${code(result.candidate.tree)}`, '',
    '| Report | Status | In the whole tree | Related to the change |', '| --- | --- | --- | --- |',
    ...result.reports.map(report =>
      `| ${report.task} | ${report.status} | ${report.total ?? 'unknown'} | ${report.relevant?.length ?? 'unknown'} |`),
  ];
  const problems = [
    ...result.problems, ...result.reports.flatMap(report => report.problems.map(problem => `${report.task}: ${problem}`)),
  ];
  if (problems.length) lines.push('', '## Problems', '', ...problems.map(problem => `- ${plain(problem)}`));
  for (const report of result.reports) {
    if (!report.relevant?.length) continue;
    lines.push('', `## ${report.task}`, '');
    if (report.kind === 'pmd') {
      const ordered = [...report.relevant].sort((a, b) => Number(b.onChangedLine) - Number(a.onChangedLine));
      lines.push(...ordered.map(finding => `- ${code(`${finding.path}:${finding.line}`)} ${finding.rule}: `
        + `${plain(finding.message)} (${finding.onChangedLine ? 'changed line' : 'changed file, line not changed'})`));
    } else {
      for (const cluster of report.relevant) {
        lines.push(`- ${cluster.tokens} tokens, ${cluster.lines} lines:`,
          ...cluster.occurrences.map(occurrence => `  - ${code(`${occurrence.path}:${occurrence.line}-${occurrence.endLine}`)} `
            + `(${occurrence.changed ? 'changed' : 'unchanged'})`));
      }
    }
  }
  return `${lines.join('\n')}\n`;
}

function main() {
  const options = parseOptions(process.argv.slice(2), { flags: ['--normalized'], values: ['--base'] }, USAGE);
  const baseRef = options.get('--base') ?? DEFAULT_BASE_REF;
  const root = git(fileURLToPath(new URL('.', import.meta.url)), 'rev-parse', '--show-toplevel').trim();
  const output = join(root, OUTPUT);
  // Before anything can fail, so an old result is never taken for this run's.
  rmSync(output, { recursive: true, force: true });

  const candidate = candidateIdentity(root, baseRef);
  const context = {
    changed: changedLines(root, candidate.base, candidate.tree),
    productionFiles: git(root, 'ls-tree', '-r', '-z', '--name-only', candidate.tree, '--', PRODUCTION)
      .split('\0').filter(path => path.endsWith('.java')),
    toPath: path => relative(root, realpathSync(path)).replaceAll('\\', '/'),
  };
  const reports = [...REPORTS, ...(options.has('--normalized') ? [NORMALIZED] : [])].map(report => {
    // One task per run: its exit code then says whether this very report is current.
    const gradle = spawnSync(resolve(root, 'backend/gradlew'), ['-p', join(root, 'backend'), '--console=plain', '--quiet', report.task],
      { cwd: root, stdio: ['ignore', 2, 2] });
    return readReport(report, gradle.status, () => readFileSync(join(root, report.file), 'utf8'), context);
  });

  const problems = [];
  if (!sameCandidate(candidate, candidateIdentity(root, baseRef))) {
    problems.push('the worktree changed while the reports were made; run again');
  }
  const complete = problems.length === 0 && reports.every(report => report.status === 'complete');
  const result = { schemaVersion: 1, advisory: true, complete, baseRef, candidate, problems, reports };
  const markdown = renderMarkdown(result);
  mkdirSync(output, { recursive: true });
  writeFileSync(join(output, 'report.json'), `${JSON.stringify(result, null, 2)}\n`);
  writeFileSync(join(output, 'report.md'), markdown);
  process.stdout.write(markdown);
  process.exitCode = complete ? 0 : 1;
}

export { parseChangedLines, changedLines, touches, parsePmd, parseCpd, relevantFindings, relevantClusters, readReport, renderMarkdown };

if (process.argv[1] && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url))) {
  try {
    main();
  } catch (error) {
    console.error(error instanceof UsageError ? error.message : `java-quality: ${error.message}`);
    process.exitCode = 2;
  }
}
