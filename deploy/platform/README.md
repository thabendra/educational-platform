# Cluster platform (PLT-11)

Everything a SPARTA cluster needs before the services: namespaces and their rules, the pinned cluster tools, the
mesh and network policies of the allowed calls, and on AWS the databases on RDS. The same script sets up kind and EKS.
Nothing is ever applied to AWS (CR-01): the AWS side is only rendered and validated in CI.

```
namespace sparta     our services    Pod Security "restricted" (enforced); every pod meshed by Linkerd (mTLS);
                                     default-deny ingress, then only the calls of allowed-calls.yaml
namespace platform   the tools       cert-manager, metrics-server, kube-state-metrics, the OpenTelemetry collector;
                                     locally ingress-nginx; on AWS External Secrets, the Load Balancer Controller,
                                     ExternalDNS, cluster-autoscaler, KEDA, and the db-bootstrap Job
namespace linkerd    the mesh        control plane (viz off); linkerd-cni in namespace linkerd-cni
```

## Running it

From the repository root, in bash (Git Bash on Windows).

| Command | What it does |
|---|---|
| `deploy/platform/install.sh local [--with linkerd] [--with observability]` | Sets up the kind cluster's platform. `deploy/local/scripts/up.sh` calls it; you rarely run it alone. The mesh is on only with `--with linkerd` (always on in CI). |
| `deploy/platform/install.sh aws` | The same for EKS, with the cluster's ids from `terraform output -raw` of `deploy/terraform/envs/aws`. Refuses any context but the EKS cluster `sparta`. Never run now (CR-01). |
| `deploy/platform/install.sh <env> --template <dir>` | Renders instead of installing: every chart with the same values and flags, and every manifest as it would be applied, into `<dir>/NN-<name>.yaml`. No cluster needed. On AWS the ids come from `ci-terraform-outputs.env` (stand-ins) or `$SPARTA_TF_OUTPUTS`. |

Safe to run again: a tool whose chart version and values are unchanged is `SKIPPED`. A failing chart is rolled back
(`--rollback-on-failure`); the script stops and names it, the tools before it stay, and the next run continues.

## Install order, and why

`versions.yaml` lists the charts in install order, one per line, pinned. Values are `values/<tool>.yaml` plus
`values/<tool>-<env>.yaml` where it exists (the collector's are PLT-08's, in `deploy/helm/otel-collector`).

1. **Namespaces** (`manifests/namespaces.yaml`) with their Pod Security labels and Linkerd annotations.
2. **cert-manager**: Linkerd's identity issuer is a cert-manager Certificate.
3. **External Secrets (aws)**: earlier than §9.2 lists it, because the Linkerd trust anchor reaches the cluster
   through it, and the control plane needs the anchor.
4. **Linkerd CRDs** (both environments, mesh on or off: the policy manifests use them), **linkerd-cni** (pods need no
   NET_ADMIN init container, which Pod Security restricted would refuse).
5. **Trust anchor and identity issuer** (`manifests/linkerd-identity.yaml`, see below), then the **control plane**,
   with the anchor's certificate as `identityTrustAnchorsPEM`. The proxy is a native sidecar, so Jobs finish when
   their main container ends.
6. **metrics-server, kube-state-metrics**, then **ingress-nginx (local)** or the **Load Balancer Controller,
   ExternalDNS, cluster-autoscaler and KEDA (aws)**, then the **OpenTelemetry collector**.
7. **Platform manifests**: `manifests/common` (PriorityClasses), then `manifests/<env>` (the quota and LimitRange of
   sparta, the generated allowed calls; on AWS the `ClusterSecretStore`, the trust anchor's ExternalSecret and KEDA's
   `ClusterTriggerAuthentication aws`).
8. **db-bootstrap (aws)**: see below. Locally PLT-02's `deploy/local/postgres/init.sh` made the databases.
9. Meshed pods that started before the mesh are restarted; then every Deployment of platform, linkerd and linkerd-cni
   must be Available, and the script prints "Platform installed in Ns" and the releases.

To upgrade a tool, change its version in `versions.yaml` in a pull request: infra.yml renders both environments and
the kind smoke installs it.

## Linkerd's trust anchor

The trust anchor (10 years) is the root every mesh identity chains to. cert-manager issues the identity issuer from it
(1 year, renewed 30 days before it ends; proxies pick up a renewed issuer without a restart).

- **Locally** it is in `deploy/local/.secrets.env` (`LINKERD_TRUST_ANCHOR_CRT` and `_KEY`, base64), made once with
  openssl. An older checkout's `deploy/local/.linkerd/ca.*` is taken over.
- **On AWS** Terraform made it (`deploy/terraform/modules/secrets`, secret `sparta/platform/linkerd-trust-anchor`);
  External Secrets copies it into `linkerd/linkerd-trust-anchor`. Terraform never renews it on its own.

**Rotating it** is a planned, manual step (an accepted risk of PLT-11). On AWS, without a break in the mesh:

1. Save the current certificate:
   `kubectl -n linkerd get secret linkerd-trust-anchor -o jsonpath='{.data.tls\.crt}' | base64 -d > old.crt`.
2. Make the new anchor: `terraform apply -replace=module.secrets.tls_private_key.linkerd_trust_anchor` in
   `deploy/terraform/envs/aws`; wait for External Secrets to sync it (up to an hour, or annotate the ExternalSecret
   with `force-sync=$(date +%s)`). Running proxies still hold certificates from the old issuer, which stays valid.
3. Trust both: `helm upgrade linkerd-control-plane ... --reuse-values --set-file identityTrustAnchorsPEM=bundle.pem`,
   where `bundle.pem` is `old.crt` followed by the new `tls.crt`; then `kubectl -n sparta rollout restart deployment`.
4. Issue a new issuer from the new anchor: `kubectl -n linkerd delete secret linkerd-identity-issuer` (cert-manager
   makes it again), then restart the meshed workloads so their certificates chain to the new anchor.
5. Drop the old anchor: run `install.sh aws` (it sets the new anchor alone and restarts the meshed pods).

Locally a short break is fine: delete the two `LINKERD_TRUST_ANCHOR_*` lines (and `deploy/local/.linkerd/` if it
exists), run `up.sh --with linkerd`, delete the Secret `linkerd/linkerd-identity-issuer`, then restart the Deployments
of namespaces linkerd and sparta.

## Allowed calls

`allowed-calls.yaml` is the only place a call between services is allowed (NFR-SE-04, §4.3). `generate-policies.py`
turns it into both layers, per environment, in `manifests/<env>/allowed-calls.generated.yaml`:

- **Linkerd**: a Server per target port (`accessPolicy: deny`) and an AuthorizationPolicy naming the callers' mesh
  identities, their service accounts. Anyone else gets 403 (HTTP) or PERMISSION_DENIED (gRPC). A row with `routes`
  gets a route per path plus a catch-all, each with its own policy: an HTTPRoute (exact path) on an HTTP/1 row, a
  Gateway API GRPCRoute on a gRPC row, whose path `/<package.Service>/<Method>` is one method (ENG-06: only chat may
  call `FriendService/AreFriends`). The GRPCRoute CRD comes with linkerd-crds (`installGatewayAPI: true`). A route's
  name is the row's and its path's; one longer than 63 characters ends in a hash of the path instead, and the
  generator refuses two objects of one kind and name (ENG-08's two SubscriptionLookupService methods).
- **NetworkPolicy**: default deny ingress in sparta, then the same callers by pod label, on the target's port and,
  for meshed callers, on 4143: mesh-to-mesh connections arrive on the target's inbound proxy port, with the real port
  in Linkerd's transport header.
- `outside` callers (the load balancer): ingress-nginx's pods locally, the public subnets on AWS.
- Rows marked `external` (outside the cluster, e.g. Redis) are checked but generate nothing.
- `platform_ports` (management, the proxy's 4191) keep Linkerd's default policy; only namespace platform may reach
  them (kubelet probes, Prometheus, the collector).

**To add a call**:

1. Add a row (or a caller in a row) to `allowed-calls.yaml`. A service's mesh identity is its chart's name, which is
   why the graphql service's chart (code in `services/bff`) must be named `graphql`.
2. Run `python deploy/platform/generate-policies.py` (needs PyYAML) and commit the table and both generated files.
   Never edit the generated files: infra.yml fails when they don't match the table (AC-10).
3. The caller's contract test doesn't see a missing row; the mesh refuses the call at run time. The kind smoke
   catches that kind of break for the calls it makes.

**Known gaps** (accepted for now):

- Locally, `outside` at mesh level is kind's whole pod network (`10.244.0.0/16`), because ingress-nginx isn't meshed;
  the NetworkPolicy still limits it to ingress-nginx's pods. On AWS it is the public subnets.
- A caller listed for a target may also reach that target's unlisted ports (such as management) through the mesh,
  because port 4143 is open to it and those ports keep Linkerd's default policy. To be tightened with an explicit
  Server for the management port.

## db-bootstrap (aws)

`jobs/db-bootstrap.sh` runs the shared `deploy/sql/bootstrap-databases.sql` (the same file PLT-02 runs locally) for
every database of every RDS instance: the 5 databases, their `<svc>_migrator` and `<svc>_app` users, the grants,
`pg_trgm`. Safe to run again. `install.sh aws` writes its inputs from `terraform output -raw db_instances`:

- ConfigMap `db-bootstrap`: the script, the SQL and the instances list.
- ExternalSecret `db-bootstrap`: the RDS master users and the services' database passwords, only in namespace
  platform.

Then it deletes the last run's Job (a Job can't be changed in place), applies `jobs/db-bootstrap.yaml` and waits for
Complete. The RDS master user is no superuser, so the SQL writes `NOSUPERUSER` only when a superuser runs it and makes
a non-superuser a member of each migrator first.

## Checks

| Check | Where | What |
|---|---|---|
| AC-8 render | infra.yml, `deploy/ci/chart-check.sh --platform` | `install.sh <env> --template` for local and aws, then kubeconform for the pinned Kubernetes version. CRD definitions are skipped (kubeconform has no schema for them; the API server validates them); the custom resources are checked against the CRD catalogue. |
| AC-9 db-bootstrap | ci.yml platform job, `deploy/platform/jobs` (Gradle) | Testcontainers: two PostgreSQL containers as core and social; the Job's script, run twice in its own image by a non-superuser master. |
| AC-10 generated policies | infra.yml | `generate-policies.py --check`; the generator's unit tests run with the other CI scripts' (`deploy/ci/test_generate_policies.py`). |
| AC-11 scaling | infra.yml, `chart-check.sh --scaling` | The library chart's KEDA ScaledObjects for chat and the worker. |
| Kind smoke | `.github/workflows/platform-smoke.yml`, `deploy/ci/platform-smoke.sh` | A fresh cluster with Linkerd and hello at 2 replicas: install time (AC-1), mTLS (AC-2), PERMISSION_DENIED (AC-3), NetworkPolicy (AC-4), Pod Security (AC-5), a node drain (AC-6), 100 requests/s during an upgrade (AC-7), a meshed migration Job (AC-12). Its smoke-only calls are in `deploy/ci/smoke/allowed-calls.yaml`. |

The kind smoke also runs on a laptop's cluster: `deploy/ci/platform-smoke.sh` after `up.sh --with linkerd` and
`deploy.sh hello --set replicas=2`, or `--only "AC-3 AC-2"` for some checks. It removes what it made and uncordons
the drained node. AC-7 needs memory: with less than about 10 GB for Docker, or the Grafana stack on, the cluster
itself stalls and requests fail for that reason.

## Good to know

- Pod Security on namespace platform is only warned and audited (baseline), not enforced: ingress-nginx on kind needs a
  hostPort, which baseline forbids.
- Pod Security refuses a root **Pod**. A root **Deployment** is stored with a warning, and its ReplicaSet can't create
  the pod (`FailedCreate`).
- The CloudWatch namespace is `SPARTA` everywhere (the collector's metrics, its IAM condition, KEDA's triggers).
