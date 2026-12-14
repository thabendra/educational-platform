#!/usr/bin/env node
// Developer / Tester guard (PreToolUse hook).
//
// The mode comes from the folder the Claude Code session was opened in
// (CLAUDE_PROJECT_DIR), never from the chat, so the model cannot switch it:
//   Sparta/        -> Developer: may not touch tests/
//   Sparta/tests/  -> Tester:    may touch only tests/, sparta-spec/, contracts/
//
// Exit code 2 blocks the tool call and shows the reason to Claude.
// This is a safety net, not a vault: it catches normal reads, searches and
// shell commands, not every possible trick.

import { readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const toWin = (p) => p.replace(/^\/([a-zA-Z])(\/|$)/, '$1:/');
const norm = (p) => toWin(p).replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase();

const repoRoot = norm(path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..'));
const testsDir = repoRoot + '/tests';

const CODE_DIRS = [
  'account-service', 'bff-service', 'chat-service', 'engagement-service', 'gateway-service',
  'notification-service', 'video-service', 'worker-service', 'frontend', 'tools',
  // PLT-01 root build: shared libraries, build logic, deployment, sample and template services
  'hello-service', '_template-service', 'build-logic', 'libs', 'deploy', 'gradle',
];
const TESTER_ALLOWED = ['tests', 'sparta-spec', 'contracts', 'status'];
// status/ is shared: both modes read it, and each writes only its own progress file.
const STATUS_WRITABLE = { developer: 'status/specs-done.txt', tester: 'status/tests-done.txt' };

let input;
try {
  input = JSON.parse(readFileSync(0, 'utf8'));
} catch {
  process.exit(0);
}

const projectDir = norm(process.env.CLAUDE_PROJECT_DIR || input.cwd || process.cwd());
const mode = projectDir === testsDir || projectDir.startsWith(testsDir + '/') ? 'tester' : 'developer';
const baseDir = norm(input.cwd || projectDir);

function block(reason) {
  process.stderr.write(`Blocked by the ${mode === 'tester' ? 'Tester' : 'Developer'} mode guard: ${reason}\n`);
  process.exit(2);
}

function resolve(p) {
  return norm(path.resolve(toWin(baseDir), toWin(String(p))));
}

// Path relative to the repo root, '' for the root itself, null when outside the repo.
function relToRepo(abs) {
  if (abs === repoRoot) return '';
  return abs.startsWith(repoRoot + '/') ? abs.slice(repoRoot.length + 1) : null;
}

const under = (rel, dir) => rel === dir || rel.startsWith(dir + '/');

function pathForbidden(abs, write = false) {
  const rel = relToRepo(abs);
  if (rel === null) return false;
  if (write && under(rel, 'status') && rel !== STATUS_WRITABLE[mode]) return true;
  if (mode === 'developer') return under(rel, 'tests');
  return !TESTER_ALLOWED.some((d) => under(rel, d));
}

// A search root is forbidden when it is (or contains) a forbidden area the search would read.
function searchRootForbidden(abs) {
  if (mode === 'developer') return pathForbidden(abs); // Grep/Glob from the root: tests/ is hidden by the Read deny rule
  if (pathForbidden(abs)) return true;
  return repoRoot === abs || repoRoot.startsWith(abs + '/'); // repo root or above
}

const codeAlt = CODE_DIRS.join('|');
const RULES = {
  developer: [
    [/(^|[^\w.-])tests[\/\\]/i, 'it names the tests/ folder'],
    [/[\/\\]tests(?=$|[\s"'`;)|&])/i, 'it names the tests/ folder'],
    [/\b(cd|ls|dir|cat|type|tree|pushd|less|more|head|tail|gci|Get-ChildItem|Get-Content|Set-Location)\s+["']?(\.[\/\\])?tests\b/i, 'it opens the tests/ folder'],
    [/\b(rg|ripgrep|ack|ag)\b|\bgrep\s+(-\w*[rR]|--recursive)|\bgit\s+grep\b|\bfindstr\b[^|]*\/s\b|\bSelect-String\b[^|]*-Recurse|\bxargs\b/i,
      'recursive searches from the shell can read tests/; use the Grep or Glob tool instead'],
    [/\bgit\s+(show|cat-file|archive|blame)\b|\bgit\s+log\b[^|]*(\s-p\b|--patch)/i,
      'this git command can print tester files; add the pathspec  -- . ":!tests"  to exclude them'],
  ],
  tester: [
    [new RegExp(`(\\.\\.[\\/\\\\]|[\\/\\\\:])(${codeAlt})\\b|\\b(${codeAlt})[\\/\\\\]`, 'i'), 'it names developer code'],
    [/(?<!\.)\.\.(?!\.)(?![\/\\](sparta-spec|contracts|status)\b)(?=$|[\/\\\s"'`;)|&])/, 'it leaves tests/ (only ../sparta-spec, ../contracts and ../status are allowed)'],
    [/\bgit\s+(show|cat-file|archive|blame|grep|whatchanged)\b|\bgit\s+log\b[^|]*(\s-p\b|--patch|--stat|--name-)/i,
      'this git command can print developer code; limit it to this folder with  -- .'],
    [/\bgit\s+diff\b(?![^|]*\s--\s+\.)/i, 'git diff can print developer code; use  git diff -- .'],
  ],
};

function checkText(text) {
  if (!text) return;
  const s = String(text);
  const exempt = mode === 'developer' && /:!tests|:\(exclude\)tests/.test(s);
  for (const [re, why] of RULES[mode]) {
    if (exempt && /git/.test(re.source)) continue;
    if (re.test(s)) block(`this command was refused because ${why}.`);
  }
}

const t = input.tool_name || '';
const ti = input.tool_input || {};

switch (t) {
  case 'Read':
  case 'Edit':
  case 'MultiEdit':
  case 'Write':
  case 'NotebookEdit': {
    const p = ti.file_path || ti.notebook_path;
    if (p && pathForbidden(resolve(p), t !== 'Read')) block(`${p} is outside what this mode may open.`);
    break;
  }
  case 'Grep':
  case 'Glob':
  case 'LS': {
    const root = resolve(ti.path || baseDir);
    if (searchRootForbidden(root)) block(`searching ${ti.path || '(session folder)'} would read files this mode may not see.`);
    checkText(ti.pattern && t === 'Glob' ? ti.pattern : '');
    checkText(ti.glob);
    break;
  }
  case 'Bash':
  case 'PowerShell':
    checkText(ti.command);
    break;
  default:
    break;
}
process.exit(0);
