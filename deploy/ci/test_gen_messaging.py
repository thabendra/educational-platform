"""Tests of gen-messaging.py (PLT-12). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import copy
import importlib.util
import io
import json
import os
import shutil
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("gen_messaging", os.path.join(HERE, "gen-messaging.py"))
gm = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gm)
REAL_CONTRACT = os.path.join(HERE, "..", "..", "contracts", "asyncapi", "events.yaml")
REAL_TOPOLOGY = os.path.join(HERE, "..", "terraform", "modules", "messaging", "topology.json")

# The shape of contracts/asyncapi/events.yaml, small: two topics, two consumer queues, one work queue.
SAMPLE = """
asyncapi: 3.0.0
channels:
  accountEvents:
    address: sparta-account-events
    x-sender: account
    messages:
      account_created: {$ref: '#/components/messages/account_created'}
      account_renamed: {$ref: '#/components/messages/account_renamed'}
    bindings: {sns: {name: sparta-account-events, ordering: {type: standard}}}
  videoEvents:
    address: sparta-video-events
    x-sender: video
    messages:
      video_published: {$ref: '#/components/messages/video_published'}
    bindings: {sns: {name: sparta-video-events}}
  chat_account_queue:
    address: sparta-chat--account-events
    bindings:
      sqs:
        queue:
          name: sparta-chat--account-events
          fifoQueue: false
          visibilityTimeout: 300
          receiveMessageWaitTime: 10
          messageRetentionPeriod: 3600
          redrivePolicy: {deadLetterQueue: {name: sparta-chat--account-events-dlq}, maxReceiveCount: 4}
        deadLetterQueue: {name: sparta-chat--account-events-dlq, fifoQueue: false, messageRetentionPeriod: 7200}
    x-subscription:
      topic: sparta-account-events
      rawMessageDelivery: true
      filterPolicy: {type: [account.renamed, account.created]}
    x-consumer: {service: chat}
  chat_video_queue:
    address: sparta-chat--video-events
    bindings:
      sqs:
        queue:
          name: sparta-chat--video-events
          redrivePolicy: {deadLetterQueue: {name: sparta-chat--video-events-dlq}}
        deadLetterQueue: {name: sparta-chat--video-events-dlq}
    x-subscription:
      topic: sparta-video-events
      rawMessageDelivery: true
      filterPolicy: {type: [video.published]}
    x-consumer: {service: chat}
  jobsQueue:
    address: sparta-jobs
    x-sender: video
    bindings:
      sqs:
        queue:
          name: sparta-jobs
          visibilityTimeout: 900
          redrivePolicy: {deadLetterQueue: {name: sparta-jobs-dlq}, maxReceiveCount: 5}
        deadLetterQueue: {name: sparta-jobs-dlq}
    x-consumer: {service: worker}
components:
  messages:
    account_created: {name: account.created}
    account_renamed: {name: account.renamed}
    video_published: {name: video.published}
  x-queue-defaults:
    longPollingSec: 20
    visibilityTimeoutSec: 60
    maxReceiveCount: 5
    retentionSec: 345600
    dlqRetentionSec: 1209600
    maxMessageBytes: 65536
x-retired-queues: []
"""

DEFAULTS = {"wait_sec": 20, "max_receive": 5, "retention_sec": 345600, "dlq_retention_sec": 1209600,
            "max_message_bytes": 65536}


class GenMessagingTest(unittest.TestCase):

    def setUp(self):
        self.doc = yaml.safe_load(SAMPLE)
        self.tmp = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def problems(self, doc):
        with self.assertRaises(gm.ContractError) as caught:
            gm.topology(doc)
        return str(caught.exception).splitlines()

    def changed(self, channel, edit):
        doc = copy.deepcopy(self.doc)
        edit(doc["channels"][channel])
        return doc

    # ── What it writes ──────────────────────────────────────────────────────────────────────────────────────────

    def test_the_sample_gives_every_topic_and_queue_with_its_settings(self):
        result = gm.topology(self.doc)
        self.assertEqual([{"name": "sparta-account-events", "sender": "account"},
                          {"name": "sparta-video-events", "sender": "video"}], result["topics"])
        self.assertEqual([
            {"name": "sparta-chat--account-events", "consumer": "chat", "sender": "account",
             "topic": "sparta-account-events", "filter_types": ["account.created", "account.renamed"],
             "visibility_sec": 300, "wait_sec": 10, "max_receive": 4, "retention_sec": 3600,
             "dlq_retention_sec": 7200, "max_message_bytes": 65536, "dlq": "sparta-chat--account-events-dlq"},
            {"name": "sparta-chat--video-events", "consumer": "chat", "sender": "video",
             "topic": "sparta-video-events", "filter_types": ["video.published"], "visibility_sec": 60,
             **DEFAULTS, "dlq": "sparta-chat--video-events-dlq"},
            {"name": "sparta-jobs", "consumer": "worker", "sender": "video", "topic": None, "filter_types": [],
             "visibility_sec": 900, **DEFAULTS, "dlq": "sparta-jobs-dlq"},
        ], result["queues"])

    def test_the_same_contract_always_gives_the_same_bytes(self):
        shuffled = copy.deepcopy(self.doc)
        shuffled["channels"] = dict(reversed(list(shuffled["channels"].items())))
        self.assertEqual(gm.render(gm.topology(self.doc)), gm.render(gm.topology(shuffled)))
        self.assertTrue(gm.render(gm.topology(self.doc)).endswith("}\n"))

    # ── What it refuses ─────────────────────────────────────────────────────────────────────────────────────────

    def test_a_topic_needs_its_sender_and_the_name_that_goes_with_it(self):
        self.assertIn("accountEvents: a topic needs x-sender (the service that publishes to it)",
                      self.problems(self.changed("accountEvents", lambda c: c.pop("x-sender"))))
        self.assertIn("accountEvents: topic sparta-account-events of x-sender chat must be called "
                      "sparta-chat-events",
                      self.problems(self.changed("accountEvents", lambda c: c.update({"x-sender": "chat"}))))

    def test_a_queue_needs_its_reader_and_a_work_queue_its_sender(self):
        self.assertIn("jobsQueue: queue sparta-jobs needs x-consumer.service (the service that reads it)",
                      self.problems(self.changed("jobsQueue", lambda c: c.pop("x-consumer"))))
        self.assertIn("jobsQueue: work queue sparta-jobs needs x-sender (the service that sends to it)",
                      self.problems(self.changed("jobsQueue", lambda c: c.pop("x-sender"))))
        self.assertIn("chat_video_queue: a consumer queue's sender is its topic's; remove x-sender",
                      self.problems(self.changed("chat_video_queue", lambda c: c.update({"x-sender": "chat"}))))

    def test_a_subscription_must_reach_a_topic_with_raw_delivery(self):
        def other_topic(c):
            c["x-subscription"]["topic"] = "sparta-chat-events"
        self.assertIn("chat_video_queue: queue sparta-chat--video-events is subscribed to sparta-chat-events, "
                      "which is not a topic here", self.problems(self.changed("chat_video_queue", other_topic)))

        def not_raw(c):
            c["x-subscription"]["rawMessageDelivery"] = False
        self.assertIn("chat_video_queue: the subscription needs rawMessageDelivery: true (listeners read the "
                      "Envelope)", self.problems(self.changed("chat_video_queue", not_raw)))

    def test_a_filter_lists_types_its_topic_carries_and_at_most_100(self):
        def empty(c):
            c["x-subscription"]["filterPolicy"] = {"type": []}
        self.assertIn("chat_video_queue: the filter policy must list the event types it lets through under `type`",
                      self.problems(self.changed("chat_video_queue", empty)))

        def foreign(c):
            c["x-subscription"]["filterPolicy"]["type"].append("account.created")
        self.assertIn("chat_video_queue: the filter lets through account.created, which sparta-video-events "
                      "doesn't carry", self.problems(self.changed("chat_video_queue", foreign)))

        def huge(c):
            c["x-subscription"]["filterPolicy"]["type"] = [f"video.t{i}" for i in range(101)]
        self.assertIn("chat_video_queue: 101 filter values, more than 100 (SNS takes 150 per policy): split the "
                      "queue", self.problems(self.changed("chat_video_queue", huge)))

    def test_a_queue_is_standard_with_its_own_dead_letter_queue(self):
        def fifo(c):
            c["bindings"]["sqs"]["queue"]["fifoQueue"] = True
        self.assertIn("jobsQueue: queue sparta-jobs is FIFO; SPARTA's queues are standard (§7.1)",
                      self.problems(self.changed("jobsQueue", fifo)))

        def other_dlq(c):
            c["bindings"]["sqs"]["deadLetterQueue"]["name"] = "sparta-shared-dlq"
        self.assertIn("jobsQueue: queue sparta-jobs needs its dead-letter queue sparta-jobs-dlq in deadLetterQueue "
                      "and redrivePolicy (has 'sparta-shared-dlq' and 'sparta-jobs-dlq')",
                      self.problems(self.changed("jobsQueue", other_dlq)))

    def test_a_setting_missing_in_the_queue_and_the_defaults_fails(self):
        doc = copy.deepcopy(self.doc)
        del doc["components"]["x-queue-defaults"]["retentionSec"]
        problems = self.problems(doc)
        self.assertIn("chat_video_queue: queue sparta-chat--video-events has no retention_sec (bindings.sqs or "
                      "x-queue-defaults.retentionSec)", problems)
        self.assertNotIn("chat_account_queue", " ".join(problems))      # it sets its own

    def test_every_problem_is_listed_at_once(self):
        doc = self.changed("jobsQueue", lambda c: (c.pop("x-sender"), c.pop("x-consumer")))
        self.assertEqual(2, len(self.problems(doc)))

    # ── A queue that is gone (AC-9) ─────────────────────────────────────────────────────────────────────────────

    def renamed(self):
        doc = copy.deepcopy(self.doc)
        channel = doc["channels"]["chat_video_queue"]
        channel["address"] = channel["bindings"]["sqs"]["queue"]["name"] = "sparta-chat--video-feed"
        channel["bindings"]["sqs"]["deadLetterQueue"]["name"] = "sparta-chat--video-feed-dlq"
        channel["bindings"]["sqs"]["queue"]["redrivePolicy"]["deadLetterQueue"]["name"] = "sparta-chat--video-feed-dlq"
        return doc

    def test_a_renamed_queue_fails_naming_it(self):
        previous = gm.topology(self.doc)
        doc = self.renamed()
        self.assertEqual(["queue sparta-chat--video-events is gone from the contract: a removed or renamed queue is "
                          "deleted with every message in it. Empty it, then list it in x-retired-queues with "
                          "retiredOn"], gm.removed_queues(doc, gm.topology(doc), previous))

    def test_a_retired_queue_may_go_and_needs_its_date(self):
        previous = gm.topology(self.doc)
        doc = self.renamed()
        doc["x-retired-queues"] = [{"name": "sparta-chat--video-events", "retiredOn": "2027-03-01"}]
        self.assertEqual([], gm.removed_queues(doc, gm.topology(doc), previous))
        doc["x-retired-queues"] = [{"name": "sparta-chat--video-events", "retiredOn": "soon"}]
        self.assertEqual(["queue sparta-chat--video-events: its x-retired-queues entry needs a retiredOn date"],
                         gm.removed_queues(doc, gm.topology(doc), previous))

    def test_a_first_run_has_nothing_to_compare(self):
        self.assertEqual([], gm.removed_queues(self.doc, gm.topology(self.doc), None))

    # ── The command ─────────────────────────────────────────────────────────────────────────────────────────────

    def run_main(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = gm.main(list(args))
        return code, err.getvalue()

    def write_contract(self, doc, name="events.yaml"):
        path = os.path.join(self.tmp, name)
        with open(path, "w", encoding="utf-8") as file:
            yaml.safe_dump(doc, file)
        return path

    def test_main_writes_the_file_and_compares_with_the_one_it_replaces(self):
        out = os.path.join(self.tmp, "topology.json")
        self.assertEqual((0, ""), self.run_main("--contract", self.write_contract(self.doc), "--out", out))
        with open(out, encoding="utf-8") as file:
            written = file.read()
        self.assertEqual(gm.render(gm.topology(self.doc)), written)

        code, err = self.run_main("--contract", self.write_contract(self.renamed()), "--out", out)
        self.assertEqual(1, code)
        self.assertIn("queue sparta-chat--video-events is gone from the contract", err)
        with open(out, encoding="utf-8") as file:
            self.assertEqual(written, file.read(), "a refused contract leaves the file as it was")

    def test_main_takes_another_previous_file_and_reports_a_bad_contract(self):
        previous = os.path.join(self.tmp, "main-topology.json")
        with open(previous, "w", encoding="utf-8") as file:
            file.write(gm.render(gm.topology(self.doc)))
        out = os.path.join(self.tmp, "new.json")
        code, err = self.run_main("--contract", self.write_contract(self.renamed()), "--out", out,
                                  "--previous", previous)
        self.assertEqual(1, code)
        self.assertFalse(os.path.exists(out))

        bad = self.changed("jobsQueue", lambda c: c.pop("x-sender"))
        code, err = self.run_main("--contract", self.write_contract(bad), "--out", out)
        self.assertEqual(1, code)
        self.assertIn("can't be turned into queues:\njobsQueue: work queue sparta-jobs needs x-sender", err)

    # ── The real contract ───────────────────────────────────────────────────────────────────────────────────────

    def test_the_real_contract_gives_the_committed_topology(self):
        result = gm.topology(gm.load_yaml(REAL_CONTRACT))
        self.assertEqual(["sparta-account-events", "sparta-chat-events", "sparta-engagement-events",
                          "sparta-video-events"], [t["name"] for t in result["topics"]])
        self.assertEqual(12, len(result["queues"]))
        self.assertEqual(10, sum(1 for q in result["queues"] if q["topic"]))
        jobs = next(q for q in result["queues"] if q["name"] == "sparta-jobs")
        self.assertEqual(("worker", "video", 900, 5), (jobs["consumer"], jobs["sender"], jobs["visibility_sec"],
                                                        jobs["max_receive"]))
        with open(REAL_TOPOLOGY, encoding="utf-8") as file:
            self.assertEqual(gm.render(result), file.read(), "run deploy/ci/gen-messaging.py and commit topology.json")
        self.assertEqual(json.loads(gm.render(result)), result)


if __name__ == "__main__":
    unittest.main()
