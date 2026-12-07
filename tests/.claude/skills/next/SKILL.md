---
name: next
description: Show where the Tester is in the SPARTA build and what to do next (write tests for a spec, finish them, merge, or switch back to Developer mode). Use when the user types /next, asks "what's next", "next spec", "are the tests done", "can I merge", or after a tester pull request is merged.
---

# Next tester step

Run `node ../status/next.mjs` and show its output to the user exactly as printed. Then act on
the state it reports:

- **NEXT** (on main): ask "Write the tests for <ID> now?" Only on yes:
  run the Start command, read the spec (`../sparta-spec/...`) and the contracts it points to
  (`../contracts/...`). Never open developer code. Write the test cases in `test-plan/` first
  (each acceptance criterion, error paths, edge cases, each role) and show them to the user.
  Then automate them where the **Write** line says, each tagged with the spec ID.
  For "Test plan only", stop after the test cases.
- **IN PROGRESS** (on a `test/` branch): go through the "finished when" checklist, check each
  box yourself (the tests compile; every acceptance criterion is covered) and report what is
  still open. Only when every box is true: run the `--mark` command, then run
  `node ../status/next.mjs` again. The tests are expected to fail until the developer builds
  the spec.
- **READY TO MERGE**: commit if the output asks. Push and open the PR only when the user says
  so. Merging happens on GitHub after CI is green; never merge yourself. After the user says
  it's merged, run the "Back here" command, then `/next` again.
- **SWITCH TO DEVELOPER MODE** or "the developer is waiting for ...": tell the user.
- **WRONG SESSION**: explain it and stop.
