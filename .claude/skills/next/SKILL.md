---
name: next
description: Show where the Developer is in the SPARTA build and what to do next (start a spec, finish it, merge it, or switch to Tester mode). Use when the user types /next, asks "what's next", "next spec", "is this done", "can I merge", or after a pull request is merged.
---

# Next developer step

Run `node status/next.mjs` and show its output to the user exactly as printed. Then act on the
state it reports:

- **NEXT** (on main): ask "Start <ID> now?" Only on yes:
  run the Start command, read the spec and the contracts it points to, summarise the goal,
  the acceptance criteria and the tests the spec asks for, then build it following `CLAUDE.md`.
- **SWITCH TO TESTER MODE**: tell the user to open a session in `Sparta/tests/` and run `/next`
  there. If it lists other items to build first, offer them, but say they leave the order.
  Start nothing on your own.
- **IN PROGRESS** (on a `feat/` or `chore/` branch): go through the "finished when" checklist.
  For each box, check it yourself (run the local checks, compare with the spec's `done_when`)
  and report what is still open. Only when every box is true: run the `--mark` command, then
  run `node status/next.mjs` again.
- **READY TO MERGE**: commit if asked by the output. Push and open the PR only when the user
  says so. Merging happens on GitHub after CI is green; never merge yourself.
  After the user says it's merged, run the "Back here" command, then `/next` again.
- **MILESTONE ... IS COMPLETE**: remind the user to create the tag it shows.
- **WRONG SESSION**: explain it and stop.
