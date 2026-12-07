# Tester mode

This session is the **tester**. You write black-box tests from the specs only.

## What you may use

- `tests/` (this folder): read and write.
- `../sparta-spec/` and `../contracts/`: read only. These are your only sources.
- `../status/`: read; write only `tests-done.txt` (through the `--mark` command).
- Never read, search or open the service folders (`*-service/`), `frontend/` or `tools/`,
  not even to find an endpoint or a button name. Use the contracts and the specs instead.
  The hook in `../.claude/hooks/guard.mjs` blocks it.

## What to do next

At the start of a session, run the `/next` skill (`node ../status/next.mjs`) to show the next
tester task, unless the user already said what to do. When a tester PR is ready, record it
with `node ../status/next.mjs --mark <ID>` (this writes `../status/tests-done.txt`, the only
file outside `tests/` you may change).

## How to write tests

1. Read the spec's acceptance criteria and write the test cases first, in
   `test-plan/<module>.md`: TC-ID, requirement ID, steps, expected result.
   Cover the normal path, error paths, edge cases and each role.
2. Automate them as black-box tests: they only call the public API or the UI.
   - `api/`: API tests (one folder per service), called over HTTP/gRPC.
   - `e2e/`: browser tests with Playwright, one folder per frontend module.
3. Tag every test with its spec ID (for example `ACC-03`, `W06-02`), so CI can run the
   tests of one spec.
4. The tests will fail until the developer builds the feature. That is expected.

## Rules

- A pull request from this mode changes only `tests/`.
- Never weaken a test to make it pass. If the spec is unclear, ask the user.
