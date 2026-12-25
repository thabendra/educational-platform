# CI pipeline (PLT-09)

How SPARTA's code gets from a pull request to a deployable image, and the runs that show each acceptance
criterion of [PLT-09](../../sparta-spec/backend/00-platform/PLT-09-ci-pipeline-template.yml).

## Workflows

| Workflow | When | What |
|---|---|---|
| `ci.yml` | every pull request, every push to `main` | `changes` decides what a change needs (`dorny/paths-filter` and `affected-services.py`); only those jobs run. `ci-gate` always runs and is the one required check. |
| `_service.yml` | called by `ci.yml`, once per affected service | build-test, chart, sonar, security; on `main` also image (tag = commit, SBOM, attestation, GHCR) and smoke on kind (moves `main-green`) |
| `contracts.yml` | contract files changed | buf breaking, the error catalogue, AsyncAPI, OpenAPI and GraphQL diffs |
| `infra.yml` | workflows, charts or Terraform changed | actionlint and pinned actions, Helm lint, Terraform validate and plan; one job per part |
| `platform-smoke.yml` | the local cluster or platform pieces changed | the whole platform on kind (`platform-smoke.sh`) |
| `rollback.yml` | by hand | the rollback drill: one service back to its previous revision, then its smoke tests, within 10 minutes |
| `security-weekly.yml` | Mondays 04:17 UTC | gitleaks over the whole history, lockfiles and Terraform with fresh databases, every service's `main-green` image |

`main` is protected: changes only through pull requests, and `ci-gate` must pass. A per-service check can't be
required directly, because GitHub never reports a check whose workflow its path filter skipped.

Image tags: `<commit>` for every image of `main`; `main-green` is the digest whose smoke tests passed last (what the
other services' smoke runs use); `main-green-prev` is the one before (what the rollback drill goes back to).

## Running the checks on a laptop

| Check | Command |
|---|---|
| build-test of a service | `./gradlew :services:hello:check` |
| which services a change runs | `python deploy/ci/affected-services.py --files '["libs/platform-core/x"]'` |
| the CI scripts' unit tests | `python -m unittest discover -s deploy/ci -p "test_*.py"` |
| secrets, dependencies, an image | `deploy/ci/security-scan.sh secrets origin/main..HEAD`, `... deps ...`, `... image ...` |
| a service's smoke stage | `deploy/ci/service-smoke.sh hello <image> <sha256:digest>` (cluster from `deploy/local/scripts/up.sh`) |
| the rollback drill | `deploy/ci/service-rollback.sh hello --drill <image>` |

## Acceptance criteria, shown with real runs

The failing ones come from throwaway draft pull requests against the PLT-09 branch, closed without merging.

| AC | Shown by | Result | Run |
|---|---|---|---|
| AC-1 | a change to `services/hello` only | only hello's pipeline runs, ci-gate green | _pending_ |
| AC-14 | a change to docs only | ✅ no service pipeline runs (service, platform, contracts, infra, smoke skipped), ci-gate green | [#48](https://github.com/thabendra/educational-platform/actions/runs/51778363932) |
| AC-2 | a change to `libs/platform-core` | ✅ the platform job and the pipeline of every service that uses it (today hello: build-test, chart, sonar, security) run, ci-gate green | [#49](https://github.com/thabendra/educational-platform/actions/runs/51778437490) |
| AC-3 | untested business logic in hello (coverage under 70 %) | build-test fails and names the coverage | _pending_ |
| AC-4 | `test_a_mutation_without_api_test_is_named` (no service has GraphQL yet; the first real proof is the first one that does) | the coverage script names the mutation | _pending_ |
| AC-5 | a field removed from a `.proto` message | buf breaking fails | _pending_ |
| AC-6 | an error code removed from the catalogue | the catalogue check fails | _pending_ |
| AC-7 | a fake AWS key in a test file | gitleaks fails | _pending_ |
| AC-8 | a dependency with a fixed critical CVE | Trivy fails | _pending_ |
| AC-9 | a string-built SQL query in hello | the Sonar quality gate fails | _pending_ |
| AC-10 | the first `main` run after PLT-09's merge | image tagged with the commit, attested, smoke on kind passes, `main-green` moves | _pending_ |
| AC-11 | `rollback.yml` for hello on kind | the previous revision is back, smoke tests pass within 10 minutes | _pending_ |
| AC-12 | `platform-smoke.sh` check PLT-09 (readiness probe on `/nope`) | the upgrade fails and Helm rolls back by itself | _pending_ |
| AC-13 | `infra.yml` actionlint on every run | no errors, every action pinned | _pending_ |
