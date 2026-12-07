#!/usr/bin/env node
// Tells you where you are and what to do next, from status/build-order.json,
// the two progress files and the current git branch.
//
//   Developer session (opened in Sparta/):        node status/next.mjs
//   Tester session    (opened in Sparta/tests/):  node ../status/next.mjs
//
// Options:
//   --mark <ID>     record that this mode finished <ID> (on the work branch, in the same PR)
//   --status        progress per milestone
//   --mode developer|tester   override the mode (normally taken from the folder)

import { readFileSync, appendFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const statusDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(statusDir, '..');
const norm = (p) => p.replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase();

const args = process.argv.slice(2);
const opt = (name) => { const i = args.indexOf(name); return i >= 0 ? (args[i + 1] ?? true) : null; };

const cwd = norm(process.cwd());
const testsDir = norm(path.join(repoRoot, 'tests'));
const mode = opt('--mode') || (cwd === testsDir || cwd.startsWith(testsDir + '/') ? 'tester' : 'developer');
const isTester = mode === 'tester';
const prefix = isTester ? '../' : '';               // paths as seen from the session folder
const me = `node ${prefix}status/next.mjs`;

const order = JSON.parse(readFileSync(path.join(statusDir, 'build-order.json'), 'utf8'));
const items = order.items;
const MNAME = order.milestone_names;
const byId = Object.fromEntries(items.map((i) => [i.id, i]));
const readIds = (f) => new Set(readFileSync(path.join(statusDir, f), 'utf8').split(/\r?\n/)
  .map((l) => l.replace(/#.*/, '').trim()).filter(Boolean));
const devDone = readIds('specs-done.txt');
const testDone = readIds('tests-done.txt');
const TLABEL = { 'T-API': 'API tests', 'T-E2E': 'Browser tests', 'T-SYS': 'System tests', 'T-PLAN': 'Test plan only', DEV: 'Developer only' };

const isDevItem = (i) => i.kind === 'spec' || i.owner === 'developer';
const isTestItem = (i) => (i.kind === 'spec' && i.tester !== 'DEV') || i.owner === 'tester';
const needsTesterFirst = (i) => (i.kind === 'spec' && i.tester !== 'DEV' && !testDone.has(i.id))
  || (i.kind === 'task' && i.owner === 'developer' && (i.depends_on || []).some((d) => !testDone.has(d)));
const depsMissingDev = (i) => (i.depends_on || []).filter((d) => byId[d] && byId[d].owner !== 'tester' && !devDone.has(d));
const mine = isTester ? testDone : devDone;
const myItems = items.filter(isTester ? isTestItem : isDevItem);
const branchOf = (i) => i.kind === 'task' ? i.branch : (isTester ? i.test_branch : i.feat_branch);
const prTitle = (i) => i.kind === 'task' ? `[${isTester ? 'T' : 'CHORE'}] ${i.id} ${i.title.split(/[(:;]/)[0].trim()}` : `[${isTester ? 'T' : 'D'}] ${i.id} ${i.title}`;

function git(...a) {
  try { return execFileSync('git', a, { cwd: repoRoot, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim(); }
  catch { return null; }
}
function msProgress(m, set, pick) {
  const all = items.filter((i) => i.milestone === m && pick(i));
  return { done: all.filter((i) => set.has(i.id)).length, total: all.length };
}

// ---- --mark ---------------------------------------------------------------
const mark = opt('--mark');
if (mark) {
  const id = String(mark).toUpperCase();
  const item = byId[id];
  if (!item) { console.error(`Unknown ID ${id}. It is not in status/build-order.json.`); process.exit(1); }
  if (!isTester && !isDevItem(item)) { console.error(`${id} is tester work; mark it from a Tester session.`); process.exit(1); }
  if (isTester && !isTestItem(item)) { console.error(`${id} has no tester work; the developer marks it.`); process.exit(1); }
  const file = isTester ? 'tests-done.txt' : 'specs-done.txt';
  if (mine.has(id)) { console.log(`${id} is already in status/${file}.`); process.exit(0); }
  if ((git('rev-parse', '--abbrev-ref', 'HEAD') || '') === 'main') {
    console.error(`Not marked: you are on main. Mark ${id} on its work branch (${branchOf(item)}), in the same PR.`); process.exit(1);
  }
  if (!isTester) {
    const miss = depsMissingDev(item);
    if (miss.length) { console.error(`Not marked: ${id} needs ${miss.join(', ')} first.`); process.exit(1); }
    if (needsTesterFirst(item)) { console.error(`Not marked: the tester work for ${id} is not merged yet (status/tests-done.txt).`); process.exit(1); }
  }
  appendFileSync(path.join(statusDir, file), id + '\n');
  console.log(`Added ${id} to status/${file}.`);
  console.log(`Now run  ${me}  again: it shows how to commit, push and merge.`);
  process.exit(0);
}

// ---- --status -------------------------------------------------------------
if (args.includes('--status')) {
  console.log(`Mode: ${isTester ? 'Tester' : 'Developer'}\n`);
  console.log('Milestone                                       Developer   Tester');
  for (const m of Object.keys(MNAME).map(Number)) {
    const d = msProgress(m, devDone, isDevItem), t = msProgress(m, testDone, isTestItem);
    console.log(`M${String(m).padEnd(3)}${MNAME[m].padEnd(44)} ${String(d.done + '/' + d.total).padEnd(11)} ${t.total ? t.done + '/' + t.total : '-'}`);
  }
  process.exit(0);
}

// ---- where am I? ----------------------------------------------------------
const out = [];
const say = (s = '') => out.push(s);
const branch = git('rev-parse', '--abbrev-ref', 'HEAD') || '(unknown)';
const dirty = (git('status', '--porcelain', '--', isTester ? 'tests' : '.', 'status') || '').split('\n').filter(Boolean).length;
const doneCount = myItems.filter((i) => mine.has(i.id)).length;

say(`Mode: ${isTester ? 'Tester' : 'Developer'}   Branch: ${branch}${dirty ? `   (${dirty} uncommitted change${dirty > 1 ? 's' : ''})` : ''}`);
say(`Progress: ${doneCount} of ${myItems.length} ${isTester ? 'tester' : 'developer'} items done`);

const m = branch.match(/^(feat|test|chore)\/((?:[a-z]+-\d+)|tst-\d+|ci-t\d+)(?:-|$)/i);
const branchItem = m ? byId[m[2].toUpperCase()] : null;
const wrongSide = (isTester && /^(feat|chore|fix)\//.test(branch)) || (!isTester && /^test\//.test(branch));

if (wrongSide) {
  say(`\nWRONG SESSION: ${branch} is ${isTester ? 'developer' : 'tester'} work.`);
  say(`  Open a ${isTester ? 'Developer session in Sparta/' : 'Tester session in Sparta/tests/'} to continue it,`);
  say(`  or leave it here with: git switch main`);
  console.log(out.join('\n')); process.exit(0);
}

if (branch !== 'main' && branchItem) {
  const i = branchItem;
  const upstream = git('rev-parse', '--abbrev-ref', '--symbolic-full-name', '@{u}');
  if (!mine.has(i.id)) {
    say(`\nIN PROGRESS: ${i.id}  ${i.title}`);
    if (i.spec_file) say(`  Spec: ${prefix}${i.spec_file}`);
    say('\n  It is finished when:');
    if (isTester && i.kind === 'task') {
      say('   [ ] the task described above works (its example test compiles and runs)');
      say('   [ ] nothing outside tests/ changed (except the --mark line)');
    } else if (isTester) {
      say('   [ ] every acceptance criterion has a test case in test-plan/ (plus error paths, edge cases, roles)');
      if (i.kind === 'spec' && i.tester !== 'T-PLAN') say(`   [ ] the cases are automated and tagged ${i.id}, and they compile`);
      say('   [ ] nothing outside tests/ changed (except the --mark line)');
    } else {
      if (i.kind === 'spec') {
        say("   [ ] everything in the spec's done_when list is true");
        say("   [ ] the spec's own tests: part is written (unit, integration, contract, ...)");
        say(`   [ ] local checks are green (${i.track === 'frontend' ? 'npm test && npm run build' : './gradlew check in the service'})`);
      } else {
        say('   [ ] the task described above works (run the workflow, or check it on a test PR)');
      }
      say('   [ ] no file under tests/ changed');
    }
    say(`\n  Then:  ${me} --mark ${i.id}`);
  } else {
    say(`\nREADY TO MERGE: ${i.id}  ${i.title}  (marked on this branch)`);
    say('  Do these in order:');
    let n = 1;
    if (dirty) say(`   ${n++}. Commit:  git add -A && git commit -m "${prTitle(i)}"`);
    say(`   ${n++}. Push:    git push -u origin ${branch}${upstream ? '   (already pushed once; push again if you made new commits)' : ''}`);
    say(`   ${n++}. Open the PR on GitHub, title: ${prTitle(i)}`);
    say(`   ${n++}. Wait for CI. ${isTester ? 'It checks the PR touches only tests/ and that the tests compile.' : 'ci-gate runs your tests and the tester tests of every spec in status/specs-done.txt.'}`);
    if (!isTester) say('        Red tester test: fix the code here. Test itself wrong: open a Tester session and fix it on its own branch.');
    say(`   ${n++}. CI green: merge it on GitHub (squash) and delete the branch there.`);
    say(`   ${n++}. Back here:  git switch main && git pull && git branch -D ${branch}`);
    say(`   ${n++}. Run  ${me}  again for the next task.`);
  }
  console.log(out.join('\n')); process.exit(0);
}

if (branch !== 'main') {
  say(`\nYou are on ${branch}, which is not a build-order branch (fix/, spec/ or other).`);
  say('  Finish it, open its PR, merge it, then: git switch main && git pull');
  console.log(out.join('\n')); process.exit(0);
}

// ---- on main: what to start next ------------------------------------------
if (dirty) say(`\nNote: main has uncommitted changes. Commit them on a branch or stash them before starting.`);

function startBlock(i) {
  if (i.spec_file) say(`  Spec:    ${prefix}${i.spec_file}`);
  const deps = i.depends_on || [];
  if (deps.length) say(`  Needs:   ${deps.map((d) => d + ((byId[d]?.owner === 'tester' ? testDone : devDone).has(d) ? ' (done)' : ' (NOT done)')).join(', ')}`);
  say(`  Start:   git switch main && git pull && git switch -c ${branchOf(i)}`);
}

if (!isTester) {
  const next = myItems.find((i) => !devDone.has(i.id));
  if (!next) { say('\nEverything is done. Tag v1.0.0 if you have not yet.'); console.log(out.join('\n')); process.exit(0); }
  const lastDone = [...myItems].reverse().find((i) => devDone.has(i.id));
  if (lastDone && lastDone.milestone < next.milestone) {
    const tag = order.milestone_tags[String(lastDone.milestone)];
    say(`\nMILESTONE M${lastDone.milestone} (${MNAME[lastDone.milestone]}) IS COMPLETE.`);
    say(`  Tag it (once): git tag ${tag} && git push origin ${tag}`);
  }
  const ms = msProgress(next.milestone, devDone, isDevItem);
  say(`\nNEXT: ${next.id}  ${next.title}`);
  say(next.kind === 'spec'
    ? `  ${next.track} · M${next.milestone} ${MNAME[next.milestone]} (${ms.done}/${ms.total} done) · tester work: ${TLABEL[next.tester]}`
    : `  one-off developer task · M${next.milestone} ${MNAME[next.milestone]}`);
  const missing = depsMissingDev(next);
  if (needsTesterFirst(next)) {
    say('\n  SWITCH TO TESTER MODE: the tester PR for this item is not merged yet.');
    say('  Open a session in Sparta/tests/, run /next there, merge that PR, then come back and run /next here.');
    const ready = myItems.filter((i) => !devDone.has(i.id) && i !== next && !depsMissingDev(i).length && !needsTesterFirst(i)).slice(0, 3);
    if (ready.length) {
      say('\n  Or build one of these first (dependencies and tester work done; this leaves the order):');
      for (const i of ready) say(`    ${i.id}  ${i.title}  (M${i.milestone})`);
    }
  } else if (missing.length) {
    say(`\n  BLOCKED: needs ${missing.join(', ')} first.`);
  } else {
    startBlock(next);
  }
} else {
  const next = myItems.find((i) => !testDone.has(i.id));
  const ahead = items.filter((i) => i.kind === 'spec' && testDone.has(i.id) && !devDone.has(i.id)).length;
  say(`Specs tested and waiting for the developer: ${ahead}`);
  if (!next) { say('\nAll tester work is done.'); console.log(out.join('\n')); process.exit(0); }
  const devNext = items.filter(isDevItem).find((i) => !devDone.has(i.id));
  if (devNext && needsTesterFirst(devNext)) {
    const blocking = devNext.kind === 'task' ? (devNext.depends_on || []).find((d) => !testDone.has(d)) : devNext.id;
    if (blocking && blocking !== next.id) say(`\nNote: the developer is waiting for your ${blocking}. Consider doing that one first.`);
    else if (blocking) say('\nThe developer is waiting for this one.');
  }
  if (ahead >= 6) say(`\nYou are ${ahead} specs ahead of the developer. A good moment to SWITCH TO DEVELOPER MODE.`);
  say(`\nNEXT: ${next.id}  ${next.title}`);
  if (next.kind === 'spec') {
    const ms = msProgress(next.milestone, testDone, isTestItem);
    say(`  ${next.track} · M${next.milestone} ${MNAME[next.milestone]} (${ms.done}/${ms.total} done) · tester work: ${TLABEL[next.tester]}`);
    const where = { 'T-API': 'test-plan/ + api/', 'T-E2E': 'test-plan/ + e2e/', 'T-SYS': 'test-plan/ + system/', 'T-PLAN': 'test-plan/ only (no automation now)' }[next.tester];
    say(`  Write:   ${where}  · tag every test with ${next.id}`);
  } else {
    say(`  one-off tester task · M${next.milestone} ${MNAME[next.milestone]}`);
  }
  startBlock(next);
}
console.log(out.join('\n'));
