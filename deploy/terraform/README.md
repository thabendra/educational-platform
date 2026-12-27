# SPARTA infrastructure (Terraform, PLT-10)

The AWS infrastructure of SPARTA as code, and the base LocalStack resources of the local environment.

> **Nothing here is ever applied to AWS (CR-01).** CI only checks the configuration and plans it offline, with fake
> credentials. `envs/local` is applied, but only to LocalStack.

The spec calls this folder `infra/terraform`; it lives in `deploy/` next to the Helm charts and the local environment.

## Layout

| Folder | What | Applied |
|---|---|---|
| `envs/bootstrap` | The state bucket `sparta-tfstate-<account id>`: KMS key, versioning, Block Public Access, `prevent_destroy` | once, by hand, the day AWS is used |
| `envs/aws` | Everything below, wired together | never now (CI plans it offline) |
| `envs/local` | The buckets (shared `s3` module), a SES test sender and a KMS key on LocalStack | by `deploy/local/scripts/up.sh` (PLT-02) |
| `modules/*` | Reusable modules with plain resources | through an env |

### Modules

| Module | Creates |
|---|---|
| `kms` | `alias/sparta-data` (databases, caches, secrets, buckets, EKS secrets) and `alias/sparta-logs` (CloudWatch Logs); yearly rotation |
| `network` | VPC `10.20.0.0/16` over 2 zones: public, private (nodes) and data subnets (no internet route); a NAT gateway per zone; the S3 gateway and 11 interface endpoints; security groups `alb`, `nodes`, `data`, `endpoints`; VPC flow logs |
| `rds` | 2 PostgreSQL 17 instances, Multi-AZ: `sparta-core` (account, video) and `sparta-social` (engagement, chat, notification); master passwords in Secrets Manager |
| `redis` | 6 replication groups (account, gateway and web with failover; video, chat and notification single node), TLS and AUTH token; `noeviction`, `volatile-ttl` for gateway |
| `secrets` | `sparta/<service>/db`, `sparta/<service>/redis`, the JWT signing key set `sparta/account/jwt-keys` (ACC-01; written by `scripts/ops/rotate-jwt-key.sh`), the web-gateway key, the CloudFront key, the origin header (same keys as PLT-02 locally) and the Linkerd trust anchor `sparta/platform/linkerd-trust-anchor` (PLT-11; 10 years, rotated by hand) |
| `s3` | The raw and media buckets with their rules (shared with `envs/local`) |
| `edge` | The Route 53 zone, the ACM certificate of the ALB, the WAF ACL `sparta-alb` |
| `ses` | The domain identity with DKIM, MAIL FROM `mail.<domain>`, a configuration set |
| `cdn` | The web distribution (origin `web-origin.<domain>`, the ALB) and the media distribution (OAC, signed stream cookies); their us-east-1 certificate and DNS records |
| `eks` | EKS 1.37 with node groups `general` and `worker` (tainted), IMDSv2 hop 1, access entries |
| `ecr` | 9 repositories `sparta/<service>`, immutable tags, scan on push |
| `github-oidc` | The OIDC provider and `sparta-ci-deploy`, trusted only from the `production` environment of this repository |
| `iam` | 15 Pod Identity roles: the 9 services in namespace `sparta`, 6 platform tools in `platform`; least privilege |
| `observability` | Log groups `/sparta/<service>`, the X-Ray group, the ALB access-log bucket |
| `budget` | `sparta-monthly`: USD 50, emails at 80 % actual and 100 % forecast |

Topics and queues come with PLT-12 (`modules/messaging`); the cluster add-ons with PLT-11. The service accounts the
`iam` module binds (`platform/aws-load-balancer-controller`, `platform/keda-operator`, ...) are the names PLT-11 must
use. `envs/aws` outputs (region, cluster name, VPC id, domain, zone id, ALB certificate, the RDS master secrets, and
`db_instances`: each RDS instance's host, master secret and databases for the db-bootstrap Job) are what
`deploy/platform/install.sh aws` reads with `terraform output -raw`; names and ids only, never a secret.

## What CI checks (`.github/workflows/infra.yml`)

| Job | Check | AC |
|---|---|---|
| `terraform` | `fmt -check`, `terraform-rules.py` (no AWS data source outside `envs/local`, no tfvars besides `ci.tfvars`), `init` against the committed lock files, `validate` | AC-1, AC-4, AC-10 |
| | tflint with the AWS ruleset, then an **offline plan** of `envs/aws` and `envs/bootstrap` (`ci.tfvars`, fake keys `test`/`test`) | AC-1 |
| | `plan-summary.py`: counts per module and type in the job summary; fails on a replace or delete of a database, cache, bucket or KMS key, and checks the expected resources, IAM, Redis eviction, the media bucket and the web distribution | AC-2, AC-6 to AC-9, AC-11 |
| | `trivy config` per env: any HIGH or CRITICAL misconfiguration fails | AC-3 |
| `terraform-local` | `envs/local` with tflocal on a fresh LocalStack: apply, then a plan that must show no changes | AC-5 |

The plans are kept as the job artifact `terraform-plans` (JSON) for the review. `security-weekly.yml` runs
`trivy config` every Monday, so new checks and expired acceptances show up without a change.

On a laptop (Docker; for the LocalStack check also `terraform` and `tflocal` of `deploy/local/versions.env`):

```bash
bash deploy/ci/terraform-check.sh          # fmt, rules, validate, tflint, offline plan, plan checks
bash deploy/ci/security-scan.sh config     # trivy config
bash deploy/ci/terraform-local-check.sh    # LocalStack on port 4567; a running local environment is not touched
```

### Rules for changes

- **Offline plan rule.** No `data "aws_…"` in `envs/aws`, `envs/bootstrap` or a module, except
  `aws_iam_policy_document`: account id, region, partition and zones are variables. `envs/local` may use them.
- **Provider versions** are exact in `versions.tf`, and every env's `.terraform.lock.hcl` is committed with the
  checksums for `linux_amd64` and `windows_amd64`. A new provider: `terraform init -backend=false`, then
  `terraform providers lock -platform=linux_amd64 -platform=windows_amd64 <provider>`, and commit the lock file.
- **No real values in the repository.** The only tfvars files are `envs/<env>/ci.tfvars`, with fake values.
- **IAM `"*"`.** A `"*"` resource needs an entry in `ALLOWED_WILDCARDS` in `deploy/ci/plan-summary.py`, with the reason
  AWS requires it; a `"*"` action is never allowed. The Load Balancer Controller's published policy is pinned in
  `modules/iam/policies/` and only listed.
- **What the plan can't show.** Most role policies and bucket policies hold ARNs that exist only after apply.
  `plan-summary.py` reads the statements of their `aws_iam_policy_document` instead. A policy statement that depends
  on such a value must be switched on by a known variable (as `cloudfront_reads` in `s3`), or it disappears from the
  plan.
- **AC-7 needs a state.** With nothing applied, every resource in the offline plan is `create`, so a replace never
  appears there. The replace check is proven by its unit tests (`deploy/ci/test_plan_summary.py`); it protects the
  plans of the day a state exists.

### Accepted trivy findings

Accepted findings are **inline, on the resource itself**, with the reason above them and an expiry date:
`#trivy:ignore:<ID>:exp:<date>`. After the date the finding fails again. This deviates from the spec's
`.trivyignore` on purpose: an ID there would hide the same mistake everywhere, a new resource included.

| ID | Where | Why |
|---|---|---|
| AWS-0011 | `cdn`: both distributions | The WAF sits on the ALB behind the web distribution; media serves only signed streams and thumbnails |
| AWS-0040, AWS-0041 | `eks`: public endpoint, open CIDRs | GitHub-hosted runners deploy over it and have no fixed addresses; narrow `api_access_cidrs` before a real apply |
| AWS-0104 | `network`: `nodes_out` | The nodes pull images from ghcr.io and call services outside AWS through NAT |
| AWS-0132 | `observability`: ALB log bucket | ALB access logs can only be written to SSE-S3 buckets |

## Off in `envs/local`

| What | Why |
|---|---|
| Intelligent-Tiering on `streams/` (`enable_intelligent_tiering = false`) | LocalStack keeps no storage classes |
| The CloudFront read statement of the media bucket (`cloudfront_reads` off) | No CloudFront locally |
| CORS on the raw bucket for `http://localhost:3000` instead of `https://app.<domain>` | The web app in development |
| `force_destroy = true` on the buckets | Throwaway LocalStack buckets |
| `kms` and `ses` modules (local resources instead) | The KMS module's `prevent_destroy` and account policy don't fit a throwaway LocalStack; local mail uses one test sender, not a domain with DKIM |
| Everything else (network, databases, caches, EKS, CloudFront, IAM, ...) | Locally that is kind, the Postgres and Redis containers and Mailpit (PLT-02) |

## The day SPARTA is really deployed (not now)

Not done now (CR-01): this is the order for later. Steps 1 to 3 stay under an hour (NFR-MA-07).

**Before the first apply:**

1. A real `<name>.tfvars` outside the repository: `account_id`, `domain`, `budget_email`, `region` and `zones` if
   not `eu-west-1`, and `offline_plan` left at `false`.
2. `admin_principals`: the IAM roles that get cluster admin. Nobody does by default, not even whoever applies.
3. `api_access_cidrs`: narrow the EKS public endpoint to known addresses, or move the deploy to self-hosted runners in
   the VPC and turn the public endpoint off.
4. Another region: pass the region's Elastic Load Balancing account to `observability` (`elb_log_account_id`; the
   default is eu-west-1's).
5. GitHub: create the environment `production`, deployable from `main` only. `sparta-ci-deploy` trusts nothing else.

**Apply:**

1. `envs/bootstrap`: `terraform apply -var-file=<name>.tfvars` once, with an admin role. It makes the state bucket.
2. `envs/aws`: `terraform init -backend-config="bucket=sparta-tfstate-<account id>" -backend-config="region=<region>"`.
3. `terraform apply -var-file=<name>.tfvars -target=module.edge.aws_route53_zone.this` first: only the Route 53
   zone (the rest of `edge` includes a certificate validation that would wait for step 4).
4. **Manual:** at the domain's registrar, set the name servers to the four of the new zone. Until then the
   certificates and the SES identity can't be validated, and the full apply would wait on them.
5. `terraform plan -var-file=<name>.tfvars -out=plan.bin`, review it (counts, `plan-summary.py`), then
   `terraform apply plan.bin`: about 30 to 40 minutes, mostly EKS and RDS.
6. PLT-11 installs the cluster add-ons; the service pipelines deploy (PLT-09).

**Manual, after the apply:**

- **Leave the SES sandbox**: a support request in the SES console (production access). Until then SES only sends to
  verified addresses, so the account service can't email users.
- Confirm that the SES domain identity and DKIM show as verified (needs step 4).

`prevent_destroy` protects the RDS instances, the raw and media buckets, the KMS keys and the state bucket: even a
real apply can't delete them by mistake.
