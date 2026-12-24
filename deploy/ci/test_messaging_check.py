"""Tests of messaging-check.py (PLT-12 AC-2, AC-3, AC-4) with an in-memory LocalStack built from the real
topology.json. Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import copy
import importlib.util
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("messaging_check", os.path.join(HERE, "messaging-check.py"))
mc = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(mc)

TOPOLOGY = mc.load_topology()
PREFIX = "arn:aws:{}:eu-west-1:000000000000:"
URL = "http://localhost:4567/000000000000/"


class FakeLocalStack:
    """SNS and SQS as the checks see them: subscriptions with filters and raw delivery, queues with redrive."""

    def __init__(self, topology):
        self.topics = [PREFIX.format("sns") + t["name"] for t in topology["topics"]]
        self.queues = {}
        for q in topology["queues"]:
            self.queues[q["dlq"]] = {"attributes": {
                "MessageRetentionPeriod": str(q["dlq_retention_sec"]), "MaximumMessageSize": str(q["max_message_bytes"]),
                "KmsMasterKeyId": "alias/sparta-local"}, "messages": []}
            self.queues[q["name"]] = {"attributes": {
                "VisibilityTimeout": str(q["visibility_sec"]), "ReceiveMessageWaitTimeSeconds": str(q["wait_sec"]),
                "MessageRetentionPeriod": str(q["retention_sec"]), "MaximumMessageSize": str(q["max_message_bytes"]),
                "KmsMasterKeyId": "alias/sparta-local",
                "RedrivePolicy": json.dumps({"deadLetterTargetArn": PREFIX.format("sqs") + q["dlq"],
                                             "maxReceiveCount": q["max_receive"]})}, "messages": []}
        self.subs = [[PREFIX.format("sns") + q["topic"], "sqs", PREFIX.format("sqs") + q["name"], {
            "RawMessageDelivery": "true", "FilterPolicyScope": "MessageAttributes",
            "FilterPolicy": json.dumps({"type": q["filter_types"]})}] for q in topology["queues"] if q["topic"]]
        self.redrive_works = True
        self.next_id = 0

    def sub(self, queue):
        return next(s for s in self.subs if s[2].endswith(":" + queue))

    # The LocalStack interface of messaging-check.py
    def topic_arns(self):
        return list(self.topics)

    def queue_urls(self):
        return [URL + name for name in self.queues]

    def queue_attributes(self, url):
        return dict(self.queues[url.rsplit("/", 1)[1]]["attributes"])

    def subscriptions(self):
        return [tuple(s) for s in self.subs]

    def _put(self, queue, body, attributes):
        self.next_id += 1
        self.queues[queue]["messages"].append({"id": f"m{self.next_id}", "body": body, "count": 0,
                                               "attributes": {k: v for k, (_, v) in attributes.items()}})

    def publish_batch(self, topic_arn, entries):
        for body, attributes in entries:
            for topic, _, endpoint, a in self.subs:
                policy = json.loads(a["FilterPolicy"])
                if topic == topic_arn and attributes["type"][1] in policy.get("type", []):
                    raw = a["RawMessageDelivery"] == "true"
                    self._put(endpoint.rsplit(":", 1)[1], body if raw else json.dumps({"Type": "Notification",
                                                                                       "Message": body}),
                              attributes if raw else {})
        return []

    def send(self, url, body, attributes):
        self._put(url.rsplit("/", 1)[1], body, attributes)

    def receive(self, url, wait=0, visibility=None):
        name = url.rsplit("/", 1)[1]
        queue = self.queues[name]
        redrive = json.loads(queue["attributes"].get("RedrivePolicy") or "{}")
        out = []
        for m in list(queue["messages"][:10]):
            if redrive and self.redrive_works and m["count"] >= int(redrive["maxReceiveCount"]):
                queue["messages"].remove(m)
                self.queues[redrive["deadLetterTargetArn"].rsplit(":", 1)[1]]["messages"].append(m)
                continue
            m["count"] += 1
            out.append({"id": m["id"], "body": m["body"], "receipt": m["id"], "receive_count": m["count"],
                        "attributes": dict(m["attributes"])})
        return out

    def delete(self, url, receipts):
        queue = self.queues[url.rsplit("/", 1)[1]]
        queue["messages"] = [m for m in queue["messages"] if m["id"] not in receipts]


def routing(aws):
    return mc.check_routing(aws, TOPOLOGY, arrival=0, grace=0, sleep=lambda s: None)


class MessagingCheckTest(unittest.TestCase):

    def setUp(self):
        self.aws = FakeLocalStack(TOPOLOGY)

    def test_a_correct_topology_passes_every_check(self):
        self.assertEqual([], mc.check_resources(self.aws, TOPOLOGY))
        self.assertEqual([], routing(self.aws))
        self.assertEqual([], mc.check_redrive(self.aws, TOPOLOGY))

    # AC-2
    def test_a_missing_dlq_fails(self):
        del self.aws.queues["sparta-jobs-dlq"]
        problems = mc.check_resources(self.aws, TOPOLOGY)
        self.assertIn("AC-2: queue sparta-jobs-dlq is missing", problems)

    def test_an_extra_topic_fails(self):
        self.aws.topics.append(PREFIX.format("sns") + "sparta-old-events")
        self.assertEqual(["AC-2: topic sparta-old-events is not in topology.json"],
                         mc.check_resources(self.aws, TOPOLOGY))

    def test_a_wrong_visibility_fails(self):
        self.aws.queues["sparta-jobs"]["attributes"]["VisibilityTimeout"] = "60"
        self.assertEqual(["AC-2: sparta-jobs has VisibilityTimeout 60, topology.json says 900"],
                         mc.check_resources(self.aws, TOPOLOGY))

    def test_a_redrive_to_another_dlq_fails(self):
        self.aws.queues["sparta-results"]["attributes"]["RedrivePolicy"] = json.dumps(
            {"deadLetterTargetArn": PREFIX.format("sqs") + "sparta-jobs-dlq", "maxReceiveCount": 5})
        [problem] = mc.check_resources(self.aws, TOPOLOGY)
        self.assertIn("sparta-results's redrive policy", problem)

    def test_an_unencrypted_queue_fails(self):
        del self.aws.queues["sparta-chat--video-events-dlq"]["attributes"]["KmsMasterKeyId"]
        self.assertEqual(["AC-2: sparta-chat--video-events-dlq has no KMS key"], mc.check_resources(self.aws, TOPOLOGY))

    def test_a_wrong_filter_fails(self):
        self.aws.sub("sparta-chat--video-events")[3]["FilterPolicy"] = json.dumps({"type": ["video.published"]})
        [problem] = mc.check_resources(self.aws, TOPOLOGY)
        self.assertIn("subscription sparta-video-events -> sparta-chat--video-events filters", problem)

    def test_raw_delivery_off_fails(self):
        self.aws.sub("sparta-notification--chat-events")[3]["RawMessageDelivery"] = "false"
        self.assertEqual(["AC-2: subscription sparta-chat-events -> sparta-notification--chat-events has no raw "
                          "delivery"], mc.check_resources(self.aws, TOPOLOGY))

    def test_a_missing_and_an_extra_subscription_fail(self):
        s = self.aws.sub("sparta-video--account-events")
        s[2] = PREFIX.format("sqs") + "sparta-jobs"
        problems = mc.check_resources(self.aws, TOPOLOGY)
        self.assertIn("AC-2: subscription sparta-account-events -> sparta-jobs (sqs) is not in topology.json", problems)
        self.assertIn("AC-2: subscription sparta-account-events -> sparta-video--account-events is missing", problems)

    # AC-3
    def test_a_filter_too_wide_delivers_where_it_shouldnt(self):
        s = self.aws.sub("sparta-video--account-events")
        s[0] = PREFIX.format("sns") + "sparta-video-events"
        s[3]["FilterPolicy"] = json.dumps({"type": ["video.published"]})
        problems = routing(self.aws)
        self.assertIn("AC-3: sparta-video--account-events got video.published, which its filter doesn't name",
                      problems)
        self.assertTrue(any("sparta-video--account-events never got account." in p for p in problems))
        self.assertTrue(any(p.startswith("AC-3: video.published reached") for p in problems))  # the spec's case

    def test_a_filter_too_narrow_misses_a_type(self):
        policy = {"type": [t for t in json.loads(self.aws.sub("sparta-chat--video-events")[3]["FilterPolicy"])["type"]
                           if t != "video.published"]}
        self.aws.sub("sparta-chat--video-events")[3]["FilterPolicy"] = json.dumps(policy)
        problems = routing(self.aws)
        self.assertIn("AC-3: sparta-chat--video-events never got video.published (its filter names it)", problems)

    def test_without_raw_delivery_the_body_is_wrapped(self):
        self.aws.sub("sparta-engagement--video-events")[3]["RawMessageDelivery"] = "false"
        problems = routing(self.aws)
        self.assertTrue(problems)
        self.assertTrue(all("sparta-engagement--video-events" in p or p.startswith("AC-3: video.published")
                            for p in problems))

    def test_a_message_left_in_a_work_queue_fails(self):
        self.aws.send(URL + "sparta-results", "{}", {"type": ("String", "processing.result")})
        self.assertEqual(["AC-3: sparta-results got an unknown message m1, which its filter doesn't name"],
                         routing(self.aws))

    def test_every_type_is_published_once(self):
        published = []
        original = self.aws.publish_batch
        self.aws.publish_batch = lambda arn, entries: published.extend(a["type"][1] for _, a in entries) or original(
            arn, entries)
        routing(self.aws)
        types = {t for q in TOPOLOGY["queues"] if q["topic"] for t in q["filter_types"]}
        self.assertEqual(sorted(types), sorted(published))
        self.assertIn("video.published", published)

    def test_messages_carry_the_relays_attributes(self):
        body, attributes = mc.envelope("video.published", "e1")
        self.assertEqual({"type": ("String", "video.published"), "schemaVersion": ("Number", "1"),
                          "eventId": ("String", "e1")}, attributes)
        envelope = json.loads(body)
        for field in ("eventId", "type", "schemaVersion", "occurredAt", "aggregateId", "aggregateVersion", "payload"):
            self.assertIn(field, envelope)

    # AC-4
    def test_no_move_to_the_dlq_fails(self):
        self.aws.redrive_works = False
        self.assertEqual(["AC-4: sparta-chat--video-events still hands out the message after 5 receives"],
                         mc.check_redrive(self.aws, TOPOLOGY))

    def test_the_receive_count_comes_from_the_topology(self):
        topology = copy.deepcopy(TOPOLOGY)
        q = next(q for q in topology["queues"] if q["name"] == mc.REDRIVE_QUEUE)
        q["max_receive"] = 3  # the queue on LocalStack still moves after 5: the check sees it isn't moved after 3
        self.assertEqual(["AC-4: sparta-chat--video-events still hands out the message after 3 receives"],
                         mc.check_redrive(self.aws, topology))

    # main
    def test_main_reports_and_fails(self):
        self.aws.sub("sparta-notification--chat-events")[3]["RawMessageDelivery"] = "false"
        with tempfile.TemporaryDirectory() as folder:
            summary = os.path.join(folder, "summary.md")
            out = io.StringIO()
            with redirect_stdout(out), mock.patch.object(mc, "ARRIVAL_SECONDS", 0),                     mock.patch.object(mc, "GRACE_SECONDS", 0):
                code = mc.main(["--endpoint", "http://localhost:4567", "--summary", summary],
                               connect=lambda endpoint: self.aws)
            self.assertEqual(1, code)
            with open(summary, encoding="utf-8") as text:
                report = text.read()
        self.assertIn("❌ AC-2", report)
        self.assertIn("has no raw delivery", report)
        self.assertIn("✅ AC-4", report)

    def test_only_a_local_endpoint(self):
        with self.assertRaises(mc.AwsError):
            mc.LocalStack("https://sqs.eu-west-1.amazonaws.com")


if __name__ == "__main__":
    unittest.main()
