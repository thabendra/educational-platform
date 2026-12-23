#!/usr/bin/env python3
"""Reads the offline plans (terraform show -json) and checks them (PLT-10 AC-2, AC-6 to AC-9, AC-11).

    python3 deploy/ci/plan-summary.py [--summary FILE] PLAN.json...        (terraform-check.sh passes every env)

Every plan: resource counts per module and type (to --summary, the job summary), and no replace or delete of a
stateful resource (database, cache, bucket, KMS key; AC-7). aws.json, the plan of envs/aws, also:
  AC-2   the expected counts and settings (RDS Multi-AZ, encrypted, not public; Redis failover; Block Public Access;
         CloudFront, WAF, NAT; a role per service, bound to its service account in the namespace sparta)
  AC-6   IAM: no "*" action or resource outside ALLOWED_WILDCARDS (each with the reason AWS needs it), and the worker
         role can't delete from the raw bucket. Most policies hold ARNs that exist only after apply, so their finished
         JSON is unknown in the plan; the statements of their aws_iam_policy_document are read instead (actions are
         always known; an unknown resource is a real ARN, never "*").
  AC-8   the Redis eviction policy of each replication group
  AC-9   the media bucket: versioning, noncurrent versions expire after 7 days, read only by the media distribution
  AC-11  the web distribution: origin web-origin.<domain> with the secret header, only /_next/static/* cached, no
         response-headers policy
Values are never printed (the plan holds generated passwords as unknown or sensitive); only names and counts.
Exit code 1 when a check fails.
"""
import argparse
import collections
import fnmatch
import json
import os
import re
import sys

STATEFUL = {"aws_db_instance", "aws_elasticache_replication_group", "aws_s3_bucket", "aws_kms_key"}

SERVICES = ["account", "video", "worker", "engagement", "chat", "notification", "gateway", "graphql", "web"]
EXPECTED_COUNTS = {
    "aws_db_instance": 2,
    "aws_elasticache_replication_group": 6,
    "aws_cloudfront_distribution": 2,
    "aws_wafv2_web_acl": 1,
    "aws_nat_gateway": 2,
}
FAILOVER_GROUPS = 3
EVICTION = {  # replication group → maxmemory-policy (AC-8; web as a session store like account, decision O1)
    "sparta-account": "noeviction", "sparta-video": "noeviction", "sparta-chat": "noeviction",
    "sparta-notification": "noeviction", "sparta-web": "noeviction", "sparta-gateway": "volatile-ttl",
}

# Where the permissions of each role are: (address pattern, role name; None: the pattern's role group).
PERMISSIONS = [
    (r'module\.iam\.data\.aws_iam_policy_document\.role\["(?P<role>[^"]+)"\]', None),
    (r'module\.iam\.aws_iam_role_policy\.(?P<role>aws_load_balancer_controller)', None),
    (r'module\.github_oidc\.data\.aws_iam_policy_document\.deploy', "ci-deploy"),
]
# The published policy of the controller (modules/iam/policies), pinned to its release and reviewed when it is bumped:
# its "*" statements are listed in the summary, not failed.
UPSTREAM = {"aws-load-balancer-controller"}
# "*" that AWS requires: (role, action) → why. A new "*" fails until it is added here, visible in the review.
ALLOWED_WILDCARDS = {
    ("ci-deploy", "ecr:GetAuthorizationToken"): "the token call has no resource-level permission",
    ("otel-collector", "xray:PutTraceSegments"): "X-Ray has no resource-level permission for writing traces",
    ("otel-collector", "xray:PutTelemetryRecords"): "X-Ray has no resource-level permission for writing traces",
    ("otel-collector", "cloudwatch:PutMetricData"): "no resource-level permission; limited by a namespace condition",
    ("cluster-autoscaler", "autoscaling:DescribeAutoScalingGroups"): "Describe calls take no resource",
    ("cluster-autoscaler", "autoscaling:DescribeAutoScalingInstances"): "Describe calls take no resource",
    ("cluster-autoscaler", "autoscaling:DescribeLaunchConfigurations"): "Describe calls take no resource",
    ("cluster-autoscaler", "autoscaling:DescribeScalingActivities"): "Describe calls take no resource",
    ("cluster-autoscaler", "autoscaling:DescribeTags"): "Describe calls take no resource",
    ("cluster-autoscaler", "ec2:DescribeImages"): "Describe calls take no resource",
    ("cluster-autoscaler", "ec2:DescribeInstanceTypes"): "Describe calls take no resource",
    ("cluster-autoscaler", "ec2:DescribeLaunchTemplateVersions"): "Describe calls take no resource",
    ("cluster-autoscaler", "ec2:GetInstanceTypesFromInstanceRequirements"): "takes no resource",
    ("cluster-autoscaler", "autoscaling:SetDesiredCapacity"): "limited by the condition on the cluster's tag",
    ("cluster-autoscaler", "autoscaling:TerminateInstanceInAutoScalingGroup"): "limited by the condition on the "
                                                                                "cluster's tag",
    ("external-dns", "route53:ListHostedZones"): "listing zones takes no resource",
    ("keda", "cloudwatch:GetMetricData"): "no resource-level permission and no namespace condition key",
}
DELETE_ACTIONS = ["s3:DeleteObject", "s3:DeleteObjectVersion"]
RAW_BUCKET = re.compile(r"^arn:[^:]+:s3:::sparta-raw-")

MEDIA = {
    "versioning": "module.s3.aws_s3_bucket_versioning.media",
    "lifecycle": "module.s3.aws_s3_bucket_lifecycle_configuration.media",
    "policy": 'module.s3.data.aws_iam_policy_document.bucket["media"]',
}
NONCURRENT_DAYS = 7
WEB_DISTRIBUTION = "module.cdn.aws_cloudfront_distribution.web"
CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad"  # the AWS managed cache policy
ORIGIN_HEADER = "X-Origin-Verify"


class Plan:
    """The parts of a plan this script reads: every planned change and the data sources read while planning."""

    def __init__(self, doc):
        self.changes = doc.get("resource_changes", [])
        self.by_address = {c["address"]: c for c in self.changes}
        self.known_data = {r["address"]: r.get("values") or {}
                           for r in _walk(doc.get("prior_state", {}).get("values", {}).get("root_module", {}))
                           if r.get("mode") == "data"}
        self.configuration = doc.get("configuration", {})

    def planned(self, resource_type):
        """The resources of a type that exist after the plan (created, kept or replaced; not deleted)."""
        return [c for c in self.changes if c["type"] == resource_type and c["mode"] == "managed"
                and c["change"]["actions"] != ["delete"]]

    def after(self, address):
        change = self.by_address.get(address)
        if change is None:
            return None, None
        return change["change"].get("after") or {}, change["change"].get("after_unknown") or {}

    def statements(self, address):
        """The statements of a policy: from a policy document (planned read, or read while planning) or from the
        known JSON of a role policy. None when they can't be read."""
        if address in self.known_data:
            return _document_statements(self.known_data[address], {})
        after, unknown = self.after(address)
        if after is None:
            return None
        if "policy" in after or "policy" in unknown:
            return _json_statements(after["policy"]) if after.get("policy") else None
        return _document_statements(after, unknown)

    def addresses(self):
        return list(self.by_address) + list(self.known_data)


def _walk(module):
    yield from module.get("resources", [])
    for child in module.get("child_modules", []):
        yield from _walk(child)


def _listify(value):
    if value is None:
        return []
    return value if isinstance(value, list) else [value]


def _document_statements(values, unknown):
    if unknown.get("statement") is True:
        return None
    found = []
    for s in values.get("statement") or []:
        found.append({
            "sid": s.get("sid") or "",
            "effect": s.get("effect") or "Allow",
            "actions": _listify(s.get("actions")),
            "not_actions": _listify(s.get("not_actions")),
            "resources": _listify(s.get("resources")),  # None: known after apply
            "not_resources": _listify(s.get("not_resources")),
            "principals": [(p.get("type"), _listify(p.get("identifiers"))) for p in s.get("principals") or []],
            "conditions": [(c.get("test"), c.get("variable")) for c in s.get("condition") or []],
        })
    return found


def _json_statements(text):
    found = []
    for s in _listify(json.loads(text).get("Statement")):
        found.append({
            "sid": s.get("Sid", ""), "effect": s.get("Effect", "Allow"),
            "actions": _listify(s.get("Action")), "not_actions": _listify(s.get("NotAction")),
            "resources": _listify(s.get("Resource")), "not_resources": _listify(s.get("NotResource")),
            "principals": [], "conditions": [(t, v) for t, c in (s.get("Condition") or {}).items() for v in c],
        })
    return found


# ── Every plan ────────────────────────────────────────────────────────────────────────────────────────────────


def counts(plan):
    """{(module, type): {action: n}} of the managed resources."""
    table = collections.defaultdict(collections.Counter)
    for c in plan.changes:
        if c["mode"] != "managed":
            continue
        module = re.sub(r"\[[^]]*\]", "", c.get("module_address") or "(root)")
        table[(module, c["type"])]["/".join(c["change"]["actions"])] += 1
    return table


def check_stateful(plan):
    problems = []
    for c in plan.changes:
        actions = c["change"]["actions"]
        if c["type"] in STATEFUL and "delete" in actions:
            what = "replaced" if "create" in actions else "deleted"
            problems.append(f"AC-7: {c['address']} would be {what} (a stateful resource: its data would be lost)")
    return problems


# ── envs/aws ──────────────────────────────────────────────────────────────────────────────────────────────────


def check_expected(plan):  # AC-2
    problems = []
    for resource_type, n in EXPECTED_COUNTS.items():
        found = len(plan.planned(resource_type))
        if found != n:
            problems.append(f"AC-2: {found} x {resource_type}, expected {n}")
    for c in plan.planned("aws_db_instance"):
        a = c["change"]["after"]
        if not (a.get("multi_az") is True and a.get("storage_encrypted") is True and a.get("publicly_accessible") is False):
            problems.append(f"AC-2: {c['address']} must be Multi-AZ, encrypted and not public")
    failover = [c for c in plan.planned("aws_elasticache_replication_group")
                if c["change"]["after"].get("automatic_failover_enabled") is True]
    if len(failover) != FAILOVER_GROUPS:
        problems.append(f"AC-2: {len(failover)} Redis replication groups with automatic failover, "
                        f"expected {FAILOVER_GROUPS}")
    buckets = plan.planned("aws_s3_bucket")
    blocked = [c for c in plan.planned("aws_s3_bucket_public_access_block")
               if all(c["change"]["after"].get(k) is True for k in
                      ("block_public_acls", "block_public_policy", "ignore_public_acls", "restrict_public_buckets"))]
    if len(blocked) < len(buckets):
        problems.append(f"AC-2: {len(buckets)} buckets but {len(blocked)} with every Block Public Access setting on")
    roles = {c["change"]["after"].get("name") for c in plan.planned("aws_iam_role")}
    bound = {(c["change"]["after"].get("namespace"), c["change"]["after"].get("service_account"))
             for c in plan.planned("aws_eks_pod_identity_association")}
    for service in SERVICES:
        if f"sparta-{service}" not in roles:
            problems.append(f"AC-2: no IAM role sparta-{service}")
        if ("sparta", service) not in bound:
            problems.append(f"AC-2: no Pod Identity association for the service account sparta/{service}")
    return problems


def role_permissions(plan):
    """{role: statements or None}."""
    found = {}
    for address in plan.addresses():
        for pattern, name in PERMISSIONS:
            m = re.fullmatch(pattern, address)
            if m:
                role = name or m.group("role").replace("_", "-")
                found[role] = plan.statements(address)
    return found


def _wildcard(value):
    return value == "*" or (isinstance(value, str) and value.endswith(":*"))


def check_iam(plan):  # AC-6
    problems, upstream = [], []
    permissions = role_permissions(plan)
    for service in SERVICES:
        if service not in permissions:
            problems.append(f"AC-6: no policy found for the role {service}")
    for role, statements in sorted(permissions.items()):
        if statements is None:
            problems.append(f"AC-6: the statements of the role {role} can't be read from the plan")
            continue
        for s in statements:
            if s["effect"] != "Allow":
                continue
            where = f"role {role}, statement {s['sid'] or '(no sid)'}"
            if s["not_actions"] or s["not_resources"]:
                problems.append(f"AC-6: {where}: NotAction/NotResource allows everything else")
            star_actions = [a for a in s["actions"] if _wildcard(a)]
            star_resource = "*" in s["resources"]
            if role in UPSTREAM:
                if star_actions or star_resource:
                    upstream.append(f"{where}: {', '.join(s['actions'])}")
                continue
            for a in star_actions:
                problems.append(f"AC-6: {where}: action {a}")
            if star_resource:
                for a in s["actions"]:
                    if (role, a) not in ALLOWED_WILDCARDS:
                        problems.append(f'AC-6: {where}: {a} on resource "*" (not in ALLOWED_WILDCARDS)')
    for s in permissions.get("worker") or []:
        deletes = [a for a in s["actions"] if any(fnmatch.fnmatchcase(d.lower(), a.lower()) for d in DELETE_ACTIONS)]
        reach = [r for r in s["resources"] if r is None or r == "*" or RAW_BUCKET.match(r)]
        if s["effect"] == "Allow" and deletes and reach:
            problems.append(f"AC-6: the worker role may delete ({', '.join(deletes)}) in statement "
                            f"{s['sid'] or '(no sid)'}, on the raw bucket or a resource not known before apply")
    return problems, upstream


def check_eviction(plan):  # AC-8
    problems = []
    policies = {}
    for c in plan.planned("aws_elasticache_parameter_group"):
        a = c["change"]["after"]
        policies[a.get("name")] = {p["name"]: p["value"] for p in a.get("parameter") or []}.get("maxmemory-policy")
    groups = {c["change"]["after"].get("replication_group_id"): c["change"]["after"].get("parameter_group_name")
              for c in plan.planned("aws_elasticache_replication_group")}
    for group, wanted in EVICTION.items():
        got = policies.get(groups.get(group))
        if got != wanted:
            problems.append(f"AC-8: {group} has maxmemory-policy {got}, expected {wanted}")
    return problems


def check_media(plan):  # AC-9
    problems = []
    versioning, _ = plan.after(MEDIA["versioning"])
    if not versioning or [v.get("status") for v in versioning.get("versioning_configuration") or []] != ["Enabled"]:
        problems.append("AC-9: versioning is not on for the media bucket")
    lifecycle, _ = plan.after(MEDIA["lifecycle"])
    days = [n.get("noncurrent_days") for r in (lifecycle or {}).get("rule") or [] if r.get("status") == "Enabled"
            for n in r.get("noncurrent_version_expiration") or []]
    if days != [NONCURRENT_DAYS]:
        problems.append(f"AC-9: noncurrent versions of media expire after {days or 'never'}, expected "
                        f"[{NONCURRENT_DAYS}] days")
    statements = plan.statements(MEDIA["policy"])
    if statements is None:
        return problems + ["AC-9: the media bucket policy can't be read from the plan"]
    readers = [s for s in statements if s["effect"] == "Allow"]
    cloudfront = [s for s in readers if s["principals"] == [("Service", ["cloudfront.amazonaws.com"])]
                  and s["actions"] == ["s3:GetObject"] and ("StringEquals", "AWS:SourceArn") in s["conditions"]]
    if len(readers) != 1 or len(cloudfront) != 1:
        problems.append("AC-9: the media bucket policy must allow exactly one reader: cloudfront.amazonaws.com, "
                        "s3:GetObject, with StringEquals AWS:SourceArn")
    # The source ARN is known only after apply; the configuration shows where it comes from.
    calls = plan.configuration.get("root_module", {}).get("module_calls", {})
    passed = calls.get("s3", {}).get("expressions", {}).get("media_distribution_arn", {}).get("references", [])
    output = (calls.get("cdn", {}).get("module", {}).get("outputs", {}).get("media_distribution_arn", {})
              .get("expression", {}).get("references", []))
    if "module.cdn.media_distribution_arn" not in passed or "aws_cloudfront_distribution.media.arn" not in output:
        problems.append("AC-9: the media bucket's reader must be module.cdn's aws_cloudfront_distribution.media")
    return problems


def check_web(plan):  # AC-11
    after, unknown = plan.after(WEB_DISTRIBUTION)
    if after is None:
        return [f"AC-11: {WEB_DISTRIBUTION} is not in the plan"]
    problems = []
    origins = after.get("origin") or []
    if len(origins) != 1 or not str(origins[0].get("domain_name", "")).startswith("web-origin."):
        problems.append("AC-11: the web distribution must have one origin, web-origin.<domain> (the ALB)")
    elif ORIGIN_HEADER not in [h.get("name") for h in origins[0].get("custom_header") or []]:
        problems.append(f"AC-11: the web origin doesn't send {ORIGIN_HEADER}")
    default = (after.get("default_cache_behavior") or [{}])[0]
    if default.get("cache_policy_id") != CACHING_DISABLED:
        problems.append("AC-11: the default behaviour of the web distribution must use CachingDisabled")
    ordered = after.get("ordered_cache_behavior") or []
    if [b.get("path_pattern") for b in ordered] != ["/_next/static/*"]:
        problems.append("AC-11: /_next/static/* must be the only cached path of the web distribution")
    behaviours = [(default, (unknown.get("default_cache_behavior") or [{}])[0])] + list(
        zip(ordered, (unknown.get("ordered_cache_behavior") or []) + [{}] * len(ordered)))
    for behaviour, behaviour_unknown in behaviours:
        if behaviour.get("response_headers_policy_id") or behaviour_unknown.get("response_headers_policy_id"):
            problems.append(f"AC-11: a response-headers policy on {behaviour.get('path_pattern', 'the default')} "
                            "would replace the web server's headers")
    return problems


# ── Output ────────────────────────────────────────────────────────────────────────────────────────────────────


def summarise(name, plan, problems, upstream):
    table = counts(plan)
    totals = collections.Counter()
    for by_action in table.values():
        totals.update(by_action)
    lines = [f"#### Plan envs/{name}: " + (", ".join(f"{n} {a}" for a, n in sorted(totals.items())) or "no changes"),
             "", "| Module | Type | Changes |", "|---|---|---|"]
    for (module, resource_type), by_action in sorted(table.items()):
        lines.append(f"| {module} | {resource_type} | "
                     + ", ".join(f"{n} {a}" for a, n in sorted(by_action.items())) + " |")
    if upstream:
        lines += ["", "<details><summary>\"*\" in the pinned upstream policies (review when bumped)</summary>", ""]
        lines += [f"- {u}" for u in upstream] + ["", "</details>"]
    lines += [""] + ([f"- ❌ {p}" for p in problems] or ["Every check passed."]) + [""]
    return "\n".join(lines)


def check(name, doc):
    """(problems, upstream wildcards, plan) of one plan; name is the env (the file's stem)."""
    plan = Plan(doc)
    problems, upstream = check_stateful(plan), []
    if name == "aws":
        problems += check_expected(plan)
        iam, upstream = check_iam(plan)
        problems += iam + check_eviction(plan) + check_media(plan) + check_web(plan)
    return problems, upstream, plan


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("plans", nargs="+")
    parser.add_argument("--summary", help="append the markdown report here (the job summary)")
    args = parser.parse_args(argv)
    failed = False
    report = []
    for path in args.plans:
        name = os.path.splitext(os.path.basename(path))[0]
        with open(path, encoding="utf-8") as text:
            problems, upstream, plan = check(name, json.load(text))
        report.append(summarise(name, plan, problems, upstream))
        planned = sum(1 for c in plan.changes if c["mode"] == "managed")
        print(f"envs/{name}: {planned} resources, " + (f"{len(problems)} problem(s)" if problems else "checks passed"))
        for p in problems:
            print(f"  {p}")
        failed = failed or bool(problems)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write("\n".join(report))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
