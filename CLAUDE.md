# SPARTA

Microservices (Spring Boot) + frontend (Next.js), built spec by spec from `sparta-spec/`.
Contracts between services live in `contracts/`.

## Session mode (Developer or Tester)

Development code and tester code are kept apart. The only things both sides share are
`sparta-spec/` and `contracts/`.

| Mode      | Session must be opened in | May read / change                                   |
|-----------|---------------------------|-----------------------------------------------------|
| Developer | `Sparta/`                 | Service folders, `frontend/`, specs, contracts       |
| Tester    | `Sparta/tests/`           | `tests/`, and read-only `sparta-spec/`, `contracts/` |

The folder decides the mode. A hook (`.claude/hooks/guard.mjs`) enforces it.

At the start of every session, before doing anything else:

- If this session was opened in `Sparta/tests/`: you are in **Tester mode**. Say so, follow
  `tests/CLAUDE.md`, and do not ask.
- If this session was opened in `Sparta/`: ask **"Which mode: Developer or Tester?"**
  - Developer: continue here, following the Developer rules below. Then run the `/next`
    skill (`node status/next.mjs`) to show the next task, unless the user already said what to do.
  - Tester: stop. Tell the user to start a new session opened in `Sparta/tests/`.
    Do not do any tester work in this session.

## What to do next: `status/`

- `status/build-order.json`: every spec and one-off task in build order (from the specs'
  `depends_on`). Generated; don't edit by hand.
- `status/specs-done.txt`: IDs whose developer PR is merged. The developer PR adds its own ID
  with `node status/next.mjs --mark <ID>`. CI runs the tester tests of every ID listed here.
- `status/tests-done.txt`: IDs whose tester PR is merged. Only the tester writes it.
- `node status/next.mjs` shows the next task; `--status` shows progress per milestone.
  The `/next` skill runs it and starts the task.

## Developer rules

- Build from the spec in `sparta-spec/`. The tester tests are a check, not the requirement.
- Never read, search or edit anything under `tests/`. If a tester test seems wrong, stop and
  tell the user; never change it.
- Never hardcode values just to make a test pass.
- Write your own unit tests next to the code (`services/<name>/src/test/`, `frontend/**/*.test.ts(x)`).
- A pull request changes either developer code or `tests/`, never both (CI checks this).
- Branch per spec: `acc-03-signup-start`, `w06-login-page`. Short-lived, merged into `main`.
