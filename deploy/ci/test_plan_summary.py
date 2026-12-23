"""Tests of plan-summary.py (PLT-10 AC-2, AC-6 to AC-9, AC-11). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import copy
import importlib.util
import json
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("plan_summary", os.path.join(HERE, "plan-summary.py"))
ps = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ps)

UNKNOWN = None  # how the plan shows a value known only after apply (with true in after_unknown)


def change(address, resource_type, after, unknown=None, actions=("create",), mode="managed"):
    module = address.rsplit(".data." if mode == "data" else f".{resource_type}.", 1)[0]
    return {"address": address, "module_address": module if module.startswith("module.") else None,
            "mode": mode, "type": resource_type,
            "change": {"actions": list(actions), "after": after, "after_unknown": unknown or {}}}


def statement(sid, actions, resources, effect=None, principals=(), conditions=()):
    return {"sid": sid, "effect": effect, "actions": actions, "not_actions": None, "resources": resources,
            "not_resources": None, "principals": [{"type": t, "identifiers": i} for t, i in principals],
            "condition": [{"test": t, "variable": v, "values": [UNKNOWN]} for t, v in conditions]}


def document(address, statements):
    return change(address, "aws_iam_policy_document", {"statement": statements}, actions=("read",), mode="data")


def good_plan():
    """A plan of envs/aws, reduced to what the checks read, that passes every check."""
    c = []
    for key in ("core", "social"):
        c.append(change(f'module.rds.aws_db_instance.this["{key}"]', "aws_db_instance",
                        {"multi_az": True, "storage_encrypted": True, "publicly_accessible": False}))
    for name, policy in (("noeviction", "noeviction"), ("volatile-ttl", "volatile-ttl")):
        c.append(change(f'module.redis.aws_elasticache_parameter_group.this["{name}"]',
                        "aws_elasticache_parameter_group",
                        {"name": f"sparta-redis7-{name}", "parameter": [{"name": "maxmemory-policy", "value": policy}]}))
    for group, failover in (("account", True), ("gateway", True), ("web", True), ("video", False),
                            ("chat", False), ("notification", False)):
        pg = "sparta-redis7-volatile-ttl" if group == "gateway" else "sparta-redis7-noeviction"
        c.append(change(f'module.redis.aws_elasticache_replication_group.this["{group}"]',
                        "aws_elasticache_replication_group",
                        {"replication_group_id": f"sparta-{group}", "automatic_failover_enabled": failover,
                         "parameter_group_name": pg}))
    for bucket in ("raw", "media"):
        c.append(change(f"module.s3.aws_s3_bucket.{bucket}", "aws_s3_bucket", {"bucket": f"sparta-{bucket}-1"}))
        c.append(change(f'module.s3.aws_s3_bucket_public_access_block.this["{bucket}"]',
                        "aws_s3_bucket_public_access_block",
                        {k: True for k in ("block_public_acls", "block_public_policy", "ignore_public_acls",
                                           "restrict_public_buckets")}))
    c.append(change("module.s3.aws_s3_bucket_versioning.media", "aws_s3_bucket_versioning",
                    {"versioning_configuration": [{"status": "Enabled"}]}))
    c.append(change("module.s3.aws_s3_bucket_lifecycle_configuration.media", "aws_s3_bucket_lifecycle_configuration",
                    {"rule": [{"status": "Enabled", "noncurrent_version_expiration": [{"noncurrent_days": 7}]},
                              {"status": "Enabled", "noncurrent_version_expiration": []}]}))
    c.append(document('module.s3.data.aws_iam_policy_document.bucket["media"]', [
        statement("TlsOnly", ["s3:*"], [UNKNOWN], effect="Deny", principals=[("*", ["*"])],
                  conditions=[("Bool", "aws:SecureTransport")]),
        statement("CloudFrontReads", ["s3:GetObject"], [UNKNOWN], principals=[("Service", ["cloudfront.amazonaws.com"])],
                  conditions=[("StringEquals", "AWS:SourceArn")]),
    ]))
    c.append(change(ps.WEB_DISTRIBUTION, "aws_cloudfront_distribution", {
        "origin": [{"domain_name": "web-origin.sparta.example", "custom_header": [{"name": "X-Origin-Verify"}]}],
        "default_cache_behavior": [{"cache_policy_id": ps.CACHING_DISABLED, "response_headers_policy_id": None}],
        "ordered_cache_behavior": [{"path_pattern": "/_next/static/*", "response_headers_policy_id": None}],
    }, {"origin": [{"custom_header": [{"value": True}]}], "ordered_cache_behavior": [{"cache_policy_id": True}]}))
    c.append(change("module.cdn.aws_cloudfront_distribution.media", "aws_cloudfront_distribution", {}))
    c.append(change("module.edge.aws_wafv2_web_acl.alb", "aws_wafv2_web_acl", {"name": "sparta-alb"}))
    for zone in ("a", "b"):
        c.append(change(f'module.network.aws_nat_gateway.this["{zone}"]', "aws_nat_gateway", {}))
    for service in ps.SERVICES:
        c.append(change(f'module.iam.aws_iam_role.this["{service}"]', "aws_iam_role", {"name": f"sparta-{service}"}))
        c.append(change(f'module.iam.aws_eks_pod_identity_association.this["{service}"]',
                        "aws_eks_pod_identity_association", {"namespace": "sparta", "service_account": service}))
        statements = [statement("OwnSecrets", ["secretsmanager:GetSecretValue"], [f"arn:aws:...:sparta/{service}/*"]),
                      statement("DataKey", ["kms:Decrypt"], [UNKNOWN])]
        if service == "worker":
            statements.append(statement("ReadRaw", ["s3:GetObject"], [UNKNOWN]))
        c.append(document(f'module.iam.data.aws_iam_policy_document.role["{service}"]', statements))
    c.append(document("module.github_oidc.data.aws_iam_policy_document.deploy",
                      [statement("EcrLogin", ["ecr:GetAuthorizationToken"], ["*"])]))
    return {
        "resource_changes": c,
        "prior_state": {"values": {"root_module": {"child_modules": [{"resources": [
            {"address": 'module.iam.data.aws_iam_policy_document.role["otel-collector"]', "mode": "data",
             "values": {"statement": [statement("Metrics", ["cloudwatch:PutMetricData"], ["*"])]}}]}]}}},
        "configuration": {"root_module": {"module_calls": {
            "s3": {"expressions": {"media_distribution_arn": {"references": ["module.cdn.media_distribution_arn",
                                                                             "module.cdn"]}}},
            "cdn": {"module": {"outputs": {"media_distribution_arn": {"expression": {"references": [
                "aws_cloudfront_distribution.media.arn", "aws_cloudfront_distribution.media"]}}}}},
        }}},
    }


class PlanSummaryTest(unittest.TestCase):

    def setUp(self):
        self.plan = good_plan()

    def find(self, address):
        return next(c for c in self.plan["resource_changes"] if c["address"] == address)

    def problems(self, name="aws"):
        return ps.check(name, self.plan)[0]

    def assertOneProblem(self, *parts):
        [problem] = self.problems()
        for part in parts:
            self.assertIn(part, problem)

    def test_the_good_plan_passes(self):
        self.assertEqual([], self.problems())

    def test_replacing_a_database_fails(self):  # AC-7
        self.find('module.rds.aws_db_instance.this["core"]')["change"]["actions"] = ["delete", "create"]
        self.assertOneProblem("AC-7", 'aws_db_instance.this["core"]', "replaced")

    def test_create_before_destroy_and_delete_also_fail(self):
        self.find("module.s3.aws_s3_bucket.raw")["change"]["actions"] = ["create", "delete"]
        self.find('module.redis.aws_elasticache_replication_group.this["chat"]')["change"]["actions"] = ["delete"]
        problems = [p for p in self.problems() if p.startswith("AC-7")]
        self.assertEqual(2, len(problems))
        self.assertTrue(any("raw would be replaced" in p for p in problems))
        self.assertTrue(any('["chat"] would be deleted' in p for p in problems))

    def test_replacing_a_stateless_resource_is_fine(self):
        self.find('module.network.aws_nat_gateway.this["a"]')["change"]["actions"] = ["delete", "create"]
        self.assertEqual([], self.problems())

    def test_other_envs_only_get_the_stateful_check(self):
        self.plan["resource_changes"] = [change("aws_s3_bucket.state", "aws_s3_bucket", {}, actions=("delete", "create"))]
        [problem] = self.problems("bootstrap")
        self.assertIn("AC-7", problem)
        self.plan["resource_changes"][0]["change"]["actions"] = ["create"]
        self.assertEqual([], self.problems("bootstrap"))

    def test_a_public_database_fails(self):  # AC-2
        self.find('module.rds.aws_db_instance.this["social"]')["change"]["after"]["publicly_accessible"] = True
        self.assertOneProblem("AC-2", '["social"]', "not public")

    def test_a_missing_nat_gateway_fails(self):
        self.plan["resource_changes"].remove(self.find('module.network.aws_nat_gateway.this["b"]'))
        self.assertOneProblem("AC-2", "1 x aws_nat_gateway, expected 2")

    def test_failover_count(self):
        self.find('module.redis.aws_elasticache_replication_group.this["web"]')["change"]["after"][
            "automatic_failover_enabled"] = False
        self.assertOneProblem("AC-2", "2 Redis replication groups with automatic failover, expected 3")

    def test_a_bucket_without_block_public_access_fails(self):
        self.find('module.s3.aws_s3_bucket_public_access_block.this["raw"]')["change"]["after"][
            "restrict_public_buckets"] = False
        self.assertOneProblem("AC-2", "2 buckets but 1")

    def test_every_service_needs_a_role_and_its_service_account(self):
        self.find('module.iam.aws_eks_pod_identity_association.this["chat"]')["change"]["after"]["namespace"] = "platform"
        self.assertOneProblem("AC-2", "sparta/chat")

    def test_a_star_resource_on_a_service_role_fails(self):  # AC-6
        doc = self.find('module.iam.data.aws_iam_policy_document.role["video"]')
        doc["change"]["after"]["statement"].append(statement("Oops", ["s3:PutObject"], ["*"]))
        self.assertOneProblem("AC-6", "role video", "Oops", 's3:PutObject on resource "*"')

    def test_a_star_action_fails_even_on_a_real_resource(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["chat"]')
        doc["change"]["after"]["statement"].append(statement("All", ["sqs:*"], [UNKNOWN]))
        self.assertOneProblem("AC-6", "role chat", "action sqs:*")

    def test_not_action_fails(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["web"]')
        doc["change"]["after"]["statement"][0]["not_actions"] = ["iam:*"]
        self.assertOneProblem("AC-6", "role web", "NotAction")

    def test_allowed_wildcards_pass_only_for_their_role(self):
        self.assertEqual([], self.problems())  # ci-deploy's token call and the collector's metrics are listed
        doc = self.find('module.iam.data.aws_iam_policy_document.role["account"]')
        doc["change"]["after"]["statement"].append(statement("Token", ["ecr:GetAuthorizationToken"], ["*"]))
        self.assertOneProblem("AC-6", "role account", "ecr:GetAuthorizationToken")

    def test_a_deny_with_star_is_fine(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["graphql"]')
        doc["change"]["after"]["statement"].append(statement("NoIam", ["iam:*"], ["*"], effect="Deny"))
        self.assertEqual([], self.problems())

    def test_the_worker_cant_delete(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["worker"]')
        doc["change"]["after"]["statement"].append(statement("Clean", ["s3:DeleteObject"], [UNKNOWN]))
        self.assertOneProblem("AC-6", "worker role may delete", "s3:DeleteObject")

    def test_the_worker_cant_delete_through_a_pattern_on_raw(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["worker"]')
        doc["change"]["after"]["statement"].append(statement("Clean", ["s3:Delete*"],
                                                             ["arn:aws:s3:::sparta-raw-123456789012/*"]))
        self.assertTrue(any("worker role may delete" in p for p in self.problems()))

    def test_the_worker_may_delete_elsewhere_by_known_arn(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["worker"]')
        doc["change"]["after"]["statement"].append(statement("Tmp", ["s3:DeleteObject"],
                                                             ["arn:aws:s3:::sparta-media-123456789012/tmp/*"]))
        self.assertEqual([], self.problems())

    def test_an_unreadable_policy_fails(self):
        doc = self.find('module.iam.data.aws_iam_policy_document.role["notification"]')
        doc["change"]["after"] = {}
        doc["change"]["after_unknown"] = {"statement": True}
        self.assertOneProblem("AC-6", "notification", "can't be read")

    def test_upstream_wildcards_are_listed_not_failed(self):
        policy = {"Statement": [{"Effect": "Allow", "Action": ["ec2:DescribeVpcs"], "Resource": "*"}]}
        self.plan["resource_changes"].append(change("module.iam.aws_iam_role_policy.aws_load_balancer_controller",
                                                    "aws_iam_role_policy", {"policy": json.dumps(policy)}))
        problems, upstream, _ = ps.check("aws", self.plan)
        self.assertEqual([], problems)
        self.assertEqual(1, len(upstream))
        self.assertIn("aws-load-balancer-controller", upstream[0])

    def test_eviction_policy(self):  # AC-8
        self.find('module.redis.aws_elasticache_replication_group.this["gateway"]')["change"]["after"][
            "parameter_group_name"] = "sparta-redis7-noeviction"
        self.assertOneProblem("AC-8", "sparta-gateway", "noeviction, expected volatile-ttl")

    def test_media_versioning_and_noncurrent_days(self):  # AC-9
        self.find("module.s3.aws_s3_bucket_versioning.media")["change"]["after"]["versioning_configuration"][0][
            "status"] = "Suspended"
        self.find("module.s3.aws_s3_bucket_lifecycle_configuration.media")["change"]["after"]["rule"][0][
            "noncurrent_version_expiration"][0]["noncurrent_days"] = 30
        problems = self.problems()
        self.assertEqual(2, len(problems))
        self.assertIn("versioning", problems[0])
        self.assertIn("[30]", problems[1])

    def test_media_needs_its_cloudfront_reader(self):
        doc = self.find('module.s3.data.aws_iam_policy_document.bucket["media"]')
        doc["change"]["after"]["statement"].pop()
        self.assertOneProblem("AC-9", "exactly one reader")

    def test_media_allows_no_second_reader(self):
        doc = self.find('module.s3.data.aws_iam_policy_document.bucket["media"]')
        doc["change"]["after"]["statement"].append(statement("Public", ["s3:GetObject"], [UNKNOWN],
                                                             principals=[("*", ["*"])]))
        self.assertOneProblem("AC-9", "exactly one reader")

    def test_media_reader_must_be_the_media_distribution(self):
        self.plan["configuration"]["root_module"]["module_calls"]["s3"]["expressions"]["media_distribution_arn"][
            "references"] = ["var.other"]
        self.assertOneProblem("AC-9", "aws_cloudfront_distribution.media")

    def test_web_origin_and_header(self):  # AC-11
        web = self.find(ps.WEB_DISTRIBUTION)["change"]["after"]
        web["origin"][0]["custom_header"] = []
        self.assertOneProblem("AC-11", "X-Origin-Verify")
        web["origin"][0]["domain_name"] = "sparta-media.s3.amazonaws.com"
        self.assertOneProblem("AC-11", "web-origin.<domain>")

    def test_web_caches_only_next_static(self):
        web = self.find(ps.WEB_DISTRIBUTION)["change"]["after"]
        web["ordered_cache_behavior"].append({"path_pattern": "/api/*"})
        self.assertOneProblem("AC-11", "only cached path")
        web["ordered_cache_behavior"].pop()
        web["default_cache_behavior"][0]["cache_policy_id"] = "some-caching-policy"
        self.assertOneProblem("AC-11", "CachingDisabled")

    def test_web_has_no_response_headers_policy(self):
        self.find(ps.WEB_DISTRIBUTION)["change"]["after_unknown"]["ordered_cache_behavior"][0][
            "response_headers_policy_id"] = True
        self.assertOneProblem("AC-11", "/_next/static/*", "response-headers policy")

    def test_counts_per_module_and_type(self):
        table = ps.counts(ps.Plan(self.plan))
        self.assertEqual({"create": 6}, dict(table[("module.redis", "aws_elasticache_replication_group")]))
        self.assertNotIn(("module.iam", "aws_iam_policy_document"), table)  # data reads aren't resources

    def test_summary_names_no_values(self):
        problems, upstream, plan = ps.check("aws", self.plan)
        text = ps.summarise("aws", plan, problems, upstream)
        self.assertIn("| module.rds | aws_db_instance | 2 create |", text)
        self.assertIn("Every check passed.", text)

    def test_main_exit_code_and_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            good, bad = os.path.join(tmp, "aws.json"), os.path.join(tmp, "bootstrap.json")
            with open(good, "w", encoding="utf-8") as out:
                json.dump(self.plan, out)
            broken = copy.deepcopy(self.plan)
            broken["resource_changes"][0]["change"]["actions"] = ["delete", "create"]
            with open(bad, "w", encoding="utf-8") as out:
                json.dump(broken, out)
            summary = os.path.join(tmp, "summary.md")
            self.assertEqual(0, ps.main([good, "--summary", summary]))
            self.assertEqual(1, ps.main([good, bad]))
            with open(summary, encoding="utf-8") as text:
                self.assertIn("#### Plan envs/aws", text.read())


if __name__ == "__main__":
    unittest.main()
