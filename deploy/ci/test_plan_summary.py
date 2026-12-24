"""Tests of plan-summary.py (PLT-10 AC-2, AC-6 to AC-9, AC-11). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import collections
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
        self.plan = messaging_plan()  # the whole good plan: PLT-10's part and PLT-12's messaging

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
        [ac6, ac5] = sorted(self.problems(), reverse=True)  # PLT-12's messaging check sees it too
        self.assertIn("AC-6: role chat, statement All: action sqs:*", ac6)
        self.assertIn("AC-5: role chat, statement All: sqs:*", ac5)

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
        problems = self.problems()
        self.assertEqual(["AC-6: the statements of the role notification can't be read from the plan"],
                         [p for p in problems if p.startswith("AC-6")])
        # and its receive grants can't be shown: PLT-12's AC-5 names each one
        self.assertTrue(all(p.startswith("AC-5: role notification lacks") for p in problems if not p.startswith("AC-6")))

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


# ── Messaging (PLT-12 AC-5, AC-6, AC-7) ───────────────────────────────────────────────────────────────────────

ACCOUNT = "123456789012"
TOPOLOGY = ps.load_topology()


def arn(service, name):
    return f"arn:aws:{service}:eu-west-1:{ACCOUNT}:{name}"


def role_arn(role):
    return f"arn:aws:iam::{ACCOUNT}:role/sparta-{role}"


def resource_policy(sid, action, resource, principal, key, value):
    return json.dumps({"Version": "2012-10-17", "Statement": [{
        "Sid": sid, "Effect": "Allow", "Principal": principal, "Action": action, "Resource": resource,
        "Condition": {"ArnEquals": {key: value}}}]})


def messaging_plan():
    """good_plan plus what the messaging module and the data key add, written out from topology.json the way the
    module does it (not with plan-summary's own functions)."""
    plan = good_plan()
    c = plan["resource_changes"]
    root = {"AWS": f"arn:aws:iam::{ACCOUNT}:root"}
    extra = collections.defaultdict(list)
    for t in TOPOLOGY["topics"]:
        extra[t["sender"]].append(statement("Publish", ["sns:Publish"], [arn("sns", t["name"])]))
        c.append(change(f'module.messaging.aws_sns_topic.topic["{t["name"]}"]', "aws_sns_topic",
                        {"name": t["name"], "kms_master_key_id": UNKNOWN}, {"kms_master_key_id": True}))
        c.append(change(ps.TOPIC_POLICY.format(t["name"]), "aws_sns_topic_policy", {"policy": resource_policy(
            "SenderPublishes", "sns:Publish", arn("sns", t["name"]), root, "aws:PrincipalArn",
            role_arn(t["sender"]))}))
    for q in TOPOLOGY["queues"]:
        name = q["name"]
        extra[q["consumer"]].append(statement("Receive", list(ps.RECEIVE), [arn("sqs", name)]))
        if q["topic"]:
            policy = resource_policy("TopicDelivers", "sqs:SendMessage", arn("sqs", name),
                                     {"Service": "sns.amazonaws.com"}, "aws:SourceArn", arn("sns", q["topic"]))
        else:
            extra[q["sender"]].append(statement("SendWork", ["sqs:SendMessage"], [arn("sqs", name)]))
            policy = resource_policy("SenderSends", "sqs:SendMessage", arn("sqs", name), root, "aws:PrincipalArn",
                                     role_arn(q["sender"]))
        for queue in (name, q["dlq"]):
            retention = q["retention_sec"] if queue == name else q["dlq_retention_sec"]
            c.append(change(f'module.messaging.aws_sqs_queue.{"queue" if queue == name else "dlq"}["{name}"]',
                            "aws_sqs_queue", {"name": queue, "kms_master_key_id": UNKNOWN,
                                              "message_retention_seconds": retention},
                            {"kms_master_key_id": True}))
        c.append(change(ps.QUEUE_POLICY.format(name), "aws_sqs_queue_policy", {"policy": policy}, {"queue_url": True}))
    for role, statements in extra.items():
        doc = next(x for x in c if x["address"] == f'module.iam.data.aws_iam_policy_document.role["{role}"]')
        doc["change"]["after"]["statement"].extend(statements)
    c.append(document('module.iam.data.aws_iam_policy_document.role["keda"]', [
        statement("ReadMetrics", ["cloudwatch:GetMetricData"], ["*"]),
        statement("JobsQueueDepth", ["sqs:GetQueueAttributes"], [arn("sqs", "sparta-jobs")])]))
    c.append(document(ps.DATA_KEY_POLICY, [
        statement("AccountAdministers", ["kms:*"], ["*"], principals=[("AWS", [f"arn:aws:iam::{ACCOUNT}:root"])]),
        statement("ServiceUseSns", ["kms:GenerateDataKey*", "kms:Decrypt"], ["*"],
                  principals=[("Service", ["sns.amazonaws.com"])], conditions=[("ArnEquals", "aws:SourceArn")]),
        statement("ServiceUseSqs", ["kms:GenerateDataKey*", "kms:Decrypt"], ["*"],
                  principals=[("Service", ["sqs.amazonaws.com"])], conditions=[("ArnEquals", "aws:SourceArn")])]))
    plan["configuration"]["root_module"]["module_calls"]["messaging"] = {
        "expressions": {"kms_key_arn": {"references": ["module.kms.data_key_arn", "module.kms"]}}}
    return plan


class MessagingPlanTest(unittest.TestCase):

    def setUp(self):
        self.plan = messaging_plan()

    def problems(self):
        return ps.check_messaging(ps.Plan(self.plan), TOPOLOGY)

    def find(self, address):
        return next(c for c in self.plan["resource_changes"] if c["address"] == address)

    def role(self, role):
        return self.find(f'module.iam.data.aws_iam_policy_document.role["{role}"]')["change"]["after"]["statement"]

    def policy(self, address):
        return json.loads(self.find(address)["change"]["after"]["policy"])

    def set_policy(self, address, policy):
        self.find(address)["change"]["after"]["policy"] = json.dumps(policy)

    def test_the_good_plan_passes(self):
        self.assertEqual([], self.problems())
        self.assertEqual([], ps.check("aws", self.plan)[0])  # and the PLT-10 checks still pass

    def test_a_wildcard_messaging_action_fails(self):  # AC-5
        self.role("chat").append(statement("All", ["sqs:*"], [arn("sqs", "sparta-chat--video-events")]))
        [problem] = self.problems()
        self.assertIn("AC-5", problem)
        self.assertIn("sqs:*", problem)

    def test_receiving_from_another_services_queue_fails(self):
        self.role("chat").append(statement("Peek", ["sqs:ReceiveMessage"], [arn("sqs", "sparta-jobs")]))
        [problem] = self.problems()
        self.assertIn("role chat may sqs:receivemessage on sparta-jobs", problem)

    def test_publishing_to_another_topic_fails(self):
        self.role("engagement").append(statement("Publish2", ["sns:Publish"], [arn("sns", "sparta-video-events")]))
        [problem] = self.problems()
        self.assertIn("role engagement may sns:publish on sparta-video-events", problem)

    def test_a_messaging_action_on_star_fails(self):
        self.role("video").append(statement("Any", ["sns:Publish"], ["*"]))
        self.assertTrue(any("AC-5" in p and "not a sns resource" in p for p in self.problems()))

    def test_a_missing_grant_fails(self):
        statements = self.role("worker")
        statements.remove(next(s for s in statements if s["sid"] == "SendWork"))
        [problem] = self.problems()
        self.assertIn("role worker lacks sqs:sendmessage on sparta-results", problem)

    def test_keda_may_only_read_the_jobs_queue(self):
        self.role("keda").append(statement("More", ["sqs:GetQueueAttributes"], [arn("sqs", "sparta-results")]))
        [problem] = self.problems()
        self.assertIn("role keda may sqs:getqueueattributes on sparta-results", problem)

    def test_a_consumer_queue_accepting_another_topic_fails(self):  # AC-6
        address = ps.QUEUE_POLICY.format("sparta-chat--video-events")
        policy = self.policy(address)
        policy["Statement"][0]["Condition"]["ArnEquals"]["aws:SourceArn"] = arn("sns", "sparta-account-events")
        self.set_policy(address, policy)
        [problem] = self.problems()
        self.assertIn("AC-6", problem)
        self.assertIn("sparta-chat--video-events must allow SendMessage only from its topic sparta-video-events",
                      problem)

    def test_a_second_writer_on_a_queue_fails(self):
        address = ps.QUEUE_POLICY.format("sparta-notification--chat-events")
        policy = self.policy(address)
        policy["Statement"].append({"Effect": "Allow", "Principal": "*", "Action": "sqs:SendMessage",
                                    "Resource": arn("sqs", "sparta-notification--chat-events")})
        self.set_policy(address, policy)
        [problem] = self.problems()
        self.assertIn("sparta-notification--chat-events", problem)

    def test_a_consumer_queue_without_a_condition_fails(self):
        address = ps.QUEUE_POLICY.format("sparta-video--account-events")
        policy = self.policy(address)
        del policy["Statement"][0]["Condition"]
        self.set_policy(address, policy)
        self.assertEqual(1, len(self.problems()))

    def test_the_jobs_queue_from_the_wrong_role_fails(self):
        address = ps.QUEUE_POLICY.format("sparta-jobs")
        policy = self.policy(address)
        policy["Statement"][0]["Condition"]["ArnEquals"]["aws:PrincipalArn"] = role_arn("worker")
        self.set_policy(address, policy)
        [problem] = self.problems()
        self.assertIn("sparta-jobs must allow SendMessage only from the role sparta-video", problem)

    def test_a_topic_policy_for_another_role_fails(self):
        address = ps.TOPIC_POLICY.format("sparta-account-events")
        policy = self.policy(address)
        policy["Statement"][0]["Condition"]["ArnEquals"]["aws:PrincipalArn"] = role_arn("chat")
        self.set_policy(address, policy)
        [problem] = self.problems()
        self.assertIn("topic policy of sparta-account-events", problem)

    def test_a_missing_queue_policy_fails(self):
        self.plan["resource_changes"].remove(self.find(ps.QUEUE_POLICY.format("sparta-results")))
        [problem] = self.problems()
        self.assertIn("queue policy of sparta-results", problem)

    def test_an_unencrypted_queue_fails(self):  # AC-7
        dlq = self.find('module.messaging.aws_sqs_queue.dlq["sparta-jobs"]')["change"]
        dlq["after"]["kms_master_key_id"], dlq["after_unknown"] = None, {}
        [problem] = self.problems()
        self.assertIn('AC-7: module.messaging.aws_sqs_queue.dlq["sparta-jobs"] is not encrypted', problem)

    def test_a_missing_topic_fails(self):
        self.plan["resource_changes"].remove(self.find('module.messaging.aws_sns_topic.topic["sparta-chat-events"]'))
        self.assertTrue(any("missing sparta-chat-events" in p for p in self.problems()))

    def test_another_key_fails(self):
        self.plan["configuration"]["root_module"]["module_calls"]["messaging"]["expressions"]["kms_key_arn"][
            "references"] = ["module.kms.logs_key_arn", "module.kms"]
        [problem] = self.problems()
        self.assertIn("kms_key_arn must be module.kms.data_key_arn", problem)

    def test_the_data_key_must_let_sns_deliver_for_these_topics_only(self):
        statements = self.find(ps.DATA_KEY_POLICY)["change"]["after"]["statement"]
        next(s for s in statements if s["sid"] == "ServiceUseSns")["condition"] = []
        [problem] = self.problems()
        self.assertIn("sns.amazonaws.com", problem)
        statements.remove(next(s for s in statements if s["sid"] == "ServiceUseSqs"))
        self.assertEqual(2, len(self.problems()))

    def test_a_queue_keeping_messages_too_long_fails(self):  # AC-8
        self.find('module.messaging.aws_sqs_queue.queue["sparta-chat--video-events"]')["change"]["after"][
            "message_retention_seconds"] = 1209600
        [problem] = self.problems()
        self.assertIn('AC-8: module.messaging.aws_sqs_queue.queue["sparta-chat--video-events"] keeps messages '
                      '1209600 s, topology.json says 345600 s', problem)

    def test_a_plan_without_messaging_fails(self):
        self.plan["resource_changes"] = [c for c in self.plan["resource_changes"]
                                         if not c["address"].startswith("module.messaging.")]
        problems = ps.check("aws", self.plan)[0]
        self.assertTrue(any(p.startswith("AC-6") for p in problems))
        self.assertTrue(any(p.startswith("AC-7") and "missing" in p for p in problems))
        self.assertTrue(any(p.startswith("AC-8") for p in problems))

    def test_the_real_topology_has_what_the_spec_lists(self):
        grants = ps.messaging_grants(TOPOLOGY)
        self.assertEqual({("sqs:getqueueattributes", "sparta-jobs")}, grants["keda"])
        self.assertEqual({"sparta-video-events"}, {n for a, n in grants["video"] if a == "sns:publish"})
        self.assertEqual({"sparta-jobs"}, {n for a, n in grants["video"] if a == "sqs:sendmessage"})
        self.assertEqual({"sparta-results"}, {n for a, n in grants["worker"] if a == "sqs:sendmessage"})
        self.assertNotIn("notification", {t["sender"] for t in TOPOLOGY["topics"]})


if __name__ == "__main__":
    unittest.main()
