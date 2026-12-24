#!/usr/bin/env python3
"""Proves the messaging topology on LocalStack (PLT-12 AC-2, AC-3, AC-4), against topology.json.

    python3 deploy/ci/messaging-check.py --endpoint http://localhost:4567 [--summary FILE] [--topology FILE]

terraform-local-check.sh runs it after the apply of envs/local on its own fresh LocalStack (infra.yml and laptops).
  AC-2  the resources are what topology.json says: topics, queues and DLQs; each queue's visibility, long polling,
        retention, size, redrive policy (its own DLQ after max_receive) and KMS key; each subscription's topic and
        queue, raw delivery, and its filter on the type message attribute, exactly
  AC-3  routing: one message for every type in the topology, published the way PLT-04's relay does (PublishBatch,
        the Envelope as body, the type, schemaVersion and eventId message attributes); every queue must receive
        exactly the messages its filter names, the body unchanged (raw delivery), with its type attribute
  AC-4  redrive: a message received max_receive times without being deleted is in the queue's DLQ on the next try
Only LocalStack: the endpoint must be http://localhost or 127.0.0.1, and the credentials are LocalStack's test/test.
Talks to it through the AWS CLI (preinstalled on GitHub's runners). Exit code 1 when a check fails.
"""
import argparse
import concurrent.futures
import datetime
import json
import os
import shutil
import subprocess
import sys
import time
import uuid

TOPOLOGY = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "terraform", "modules", "messaging",
                        "topology.json")
REGION = "eu-west-1"
# AC-3 as the spec writes it: this type arrives in these queues and not in that one.
SPEC_ROUTE = ("video.published",
              {"sparta-engagement--video-events", "sparta-chat--video-events", "sparta-notification--video-events"},
              "sparta-video--account-events")
REDRIVE_QUEUE = "sparta-chat--video-events"  # AC-4's queue; every queue's redrive setting is checked by AC-2
ARRIVAL_SECONDS = 20  # the longest wait for the expected messages
GRACE_SECONDS = 3     # then how long a wrong delivery gets to show up (LocalStack fans out at once)
PARALLEL = 8          # AWS CLI calls at a time: each one starts a process (about 1 s on Linux, 3 s on Windows)


def parallel(function, items):
    """[function(item)] in the items' order, PARALLEL at a time."""
    with concurrent.futures.ThreadPoolExecutor(max_workers=PARALLEL) as pool:
        return list(pool.map(function, items))


class AwsError(Exception):
    pass


class LocalStack:
    """The few SNS and SQS calls the checks need, through the AWS CLI."""

    def __init__(self, endpoint, region=REGION):
        if not endpoint.startswith(("http://localhost:", "http://127.0.0.1:")):
            raise AwsError(f"{endpoint} is not a LocalStack on this computer")
        self.aws = shutil.which("aws")
        if not self.aws:
            raise AwsError("the AWS CLI (aws) is not installed")
        self.endpoint, self.region = endpoint, region
        self.env = dict(os.environ, AWS_ACCESS_KEY_ID="test", AWS_SECRET_ACCESS_KEY="test", AWS_DEFAULT_REGION=region,
                        AWS_PAGER="")
        self.env.pop("AWS_PROFILE", None)
        self.env.pop("AWS_SESSION_TOKEN", None)

    def _call(self, service, operation, **params):
        args = [self.aws, service, operation, "--endpoint-url", self.endpoint, "--region", self.region,
                "--output", "json"]
        for name, value in params.items():
            args += ["--" + name.replace("_", "-"), value if isinstance(value, str) else json.dumps(value)]
        done = subprocess.run(args, capture_output=True, text=True, env=self.env, timeout=60)
        if done.returncode != 0:
            raise AwsError(f"aws {service} {operation}: {done.stderr.strip()[-400:]}")
        return json.loads(done.stdout) if done.stdout.strip() else {}

    def topic_arns(self):
        return [t["TopicArn"] for t in self._call("sns", "list-topics").get("Topics", [])]

    def queue_urls(self):
        return self._call("sqs", "list-queues").get("QueueUrls", [])

    def queue_attributes(self, url):
        return self._call("sqs", "get-queue-attributes", queue_url=url, attribute_names="All").get("Attributes", {})

    def subscriptions(self):
        """[(topic ARN, protocol, endpoint, attributes)]."""
        listed = self._call("sns", "list-subscriptions").get("Subscriptions", [])
        attributes = parallel(lambda s: self._call("sns", "get-subscription-attributes", subscription_arn=s[
            "SubscriptionArn"]).get("Attributes", {}), listed)
        return [(s["TopicArn"], s["Protocol"], s["Endpoint"], a) for s, a in zip(listed, attributes)]

    def publish_batch(self, topic_arn, entries):
        """entries: [(body, {attribute: (data type, value)})]. Returns the failed entries."""
        request = [{"Id": str(i), "Message": body,
                    "MessageAttributes": {k: {"DataType": t, "StringValue": v} for k, (t, v) in attributes.items()}}
                   for i, (body, attributes) in enumerate(entries)]
        return self._call("sns", "publish-batch", topic_arn=topic_arn,
                          publish_batch_request_entries=request).get("Failed", [])

    def send(self, url, body, attributes):
        self._call("sqs", "send-message", queue_url=url, message_body=body,
                   message_attributes={k: {"DataType": t, "StringValue": v} for k, (t, v) in attributes.items()})

    def receive(self, url, wait=0, visibility=None):
        """[{id, body, receipt, receive_count, attributes {name: value}}], at most 10."""
        params = {"queue_url": url, "max_number_of_messages": "10", "wait_time_seconds": str(wait),
                  "message_attribute_names": "All", "attribute_names": "All"}
        if visibility is not None:
            params["visibility_timeout"] = str(visibility)
        return [{"id": m["MessageId"], "body": m["Body"], "receipt": m["ReceiptHandle"],
                 "receive_count": int(m.get("Attributes", {}).get("ApproximateReceiveCount", "0")),
                 "attributes": {k: v.get("StringValue") for k, v in (m.get("MessageAttributes") or {}).items()}}
                for m in self._call("sqs", "receive-message", **params).get("Messages", [])]

    def delete(self, url, receipts):
        """Deletes up to 10 received messages in one call."""
        self._call("sqs", "delete-message-batch", queue_url=url,
                   entries=[{"Id": str(i), "ReceiptHandle": r} for i, r in enumerate(receipts)])


def load_topology(path=TOPOLOGY):
    with open(path, encoding="utf-8") as text:
        return json.load(text)


def _name(arn_or_url):
    return arn_or_url.rstrip("/").replace(":", "/").rsplit("/", 1)[-1]


# ── AC-2 ──────────────────────────────────────────────────────────────────────────────────────────────────────


def _differ(what, wanted, found):
    problems = [f"AC-2: {what} {n} is missing" for n in sorted(wanted - found)]
    return problems + [f"AC-2: {what} {n} is not in topology.json" for n in sorted(found - wanted)]


def check_resources(aws, topology):
    topics = {t["name"] for t in topology["topics"]}
    problems = _differ("topic", topics, {_name(a) for a in aws.topic_arns()})

    urls = {_name(u): u for u in aws.queue_urls()}
    queues = {q["name"] for q in topology["queues"]} | {q["dlq"] for q in topology["queues"]}
    problems += _differ("queue", queues, set(urls))
    present = sorted(queues & set(urls))
    by_queue = dict(zip(present, parallel(lambda n: aws.queue_attributes(urls[n]), present)))
    for q in topology["queues"]:
        for name, wanted in ((q["name"], {
            "VisibilityTimeout": q["visibility_sec"], "ReceiveMessageWaitTimeSeconds": q["wait_sec"],
            "MessageRetentionPeriod": q["retention_sec"], "MaximumMessageSize": q["max_message_bytes"],
        }), (q["dlq"], {"MessageRetentionPeriod": q["dlq_retention_sec"], "MaximumMessageSize": q["max_message_bytes"]})):
            if name not in urls:
                continue
            attributes = by_queue[name]
            for key, value in wanted.items():
                if str(attributes.get(key)) != str(value):
                    problems.append(f"AC-2: {name} has {key} {attributes.get(key)}, topology.json says {value}")
            if not attributes.get("KmsMasterKeyId"):
                problems.append(f"AC-2: {name} has no KMS key")
            if name == q["name"]:
                redrive = json.loads(attributes.get("RedrivePolicy") or "{}")
                if (_name(redrive.get("deadLetterTargetArn", "")) != q["dlq"]
                        or str(redrive.get("maxReceiveCount")) != str(q["max_receive"])):
                    problems.append(f"AC-2: {name}'s redrive policy is {redrive or 'missing'}, expected {q['dlq']} "
                                    f"after {q['max_receive']} receives")

    wanted = {(q["topic"], q["name"]): q for q in topology["queues"] if q["topic"] is not None}
    found = {}
    for topic_arn, protocol, endpoint, attributes in aws.subscriptions():
        key = (_name(topic_arn), _name(endpoint))
        if protocol != "sqs" or key not in wanted:
            problems.append(f"AC-2: subscription {key[0]} -> {key[1]} ({protocol}) is not in topology.json")
            continue
        found[key] = attributes
    for key, q in sorted(wanted.items()):
        attributes = found.get(key)
        where = f"subscription {key[0]} -> {key[1]}"
        if attributes is None:
            problems.append(f"AC-2: {where} is missing")
            continue
        if attributes.get("RawMessageDelivery") != "true":
            problems.append(f"AC-2: {where} has no raw delivery")
        if attributes.get("FilterPolicyScope", "MessageAttributes") != "MessageAttributes":
            problems.append(f"AC-2: {where} filters on {attributes.get('FilterPolicyScope')}, not the message "
                            "attributes")
        policy = json.loads(attributes.get("FilterPolicy") or "{}")
        if set(policy) != {"type"} or sorted(policy["type"]) != sorted(q["filter_types"]):
            problems.append(f"AC-2: {where} filters {policy or 'nothing'}, topology.json says "
                            f"{{'type': {q['filter_types']}}}")
    return problems


# ── AC-3 ──────────────────────────────────────────────────────────────────────────────────────────────────────


def envelope(event_type, event_id):
    """A test Envelope (CON-01's required fields) and the relay's message attributes (PLT-04)."""
    body = json.dumps({
        "eventId": event_id, "type": event_type, "schemaVersion": 1,
        "occurredAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ"),
        "aggregateId": str(uuid.uuid4()), "aggregateVersion": 1, "requestId": None,
        "payload": {"check": "PLT-12 messaging-check"},
    }, separators=(",", ":"))
    return body, {"type": ("String", event_type), "schemaVersion": ("Number", "1"), "eventId": ("String", event_id)}


def check_routing(aws, topology, arrival=None, grace=None, clock=time.monotonic, sleep=time.sleep):
    arrival = ARRIVAL_SECONDS if arrival is None else arrival
    grace = GRACE_SECONDS if grace is None else grace
    problems = []
    urls = {_name(u): u for u in aws.queue_urls()}
    topic_arns = {_name(a): a for a in aws.topic_arns()}
    sent = {}  # eventId -> (type, body)
    for t in topology["topics"]:
        types = sorted({ty for q in topology["queues"] if q["topic"] == t["name"] for ty in q["filter_types"]})
        entries = []
        for event_type in types:
            event_id = str(uuid.uuid4())
            body, attributes = envelope(event_type, event_id)
            sent[event_id] = (event_type, body)
            entries.append((body, attributes))
        for start in range(0, len(entries), 10):  # PublishBatch takes 10 at most
            if t["name"] not in topic_arns:
                problems.append(f"AC-3: topic {t['name']} is missing: nothing published")
                break
            failed = aws.publish_batch(topic_arns[t["name"]], entries[start:start + 10])
            problems += [f"AC-3: publishing to {t['name']} failed: {f}" for f in failed]

    by_type = {ty: eid for eid, (ty, _) in sent.items()}
    expected = {q["name"]: {by_type[ty] for ty in q["filter_types"]} for q in topology["queues"]}
    received = {name: {} for name in urls}

    def drain_one(name):  # one thread per queue: received[name] is only touched here
        while True:
            messages = aws.receive(urls[name])
            for m in messages:
                received[name][m["attributes"].get("eventId") or m["id"]] = m
            if messages:
                aws.delete(urls[name], [m["receipt"] for m in messages])
            if len(messages) < 10:
                break

    def drain(names):
        parallel(drain_one, names)

    deadline = clock() + arrival
    while True:
        waiting = [n for n in urls if not expected.get(n, set()) <= set(received[n])]
        if not waiting or clock() >= deadline:
            break
        drain(waiting)
        sleep(0.5)
    sleep(grace)
    drain(list(urls))

    for name in sorted(urls):
        got, wanted = received[name], expected.get(name, set())
        for event_id in sorted(wanted - set(got), key=lambda e: sent[e][0]):
            problems.append(f"AC-3: {name} never got {sent[event_id][0]} (its filter names it)")
        for event_id, m in sorted(got.items()):
            if event_id not in wanted:
                what = sent[event_id][0] if event_id in sent else f"an unknown message {m['id']}"
                problems.append(f"AC-3: {name} got {what}, which its filter doesn't name")
            elif m["body"] != sent[event_id][1]:
                problems.append(f"AC-3: {name} got {sent[event_id][0]} with another body (raw delivery off?)")
            elif m["attributes"].get("type") != sent[event_id][0]:
                problems.append(f"AC-3: {name} got {sent[event_id][0]} without its type attribute")
    event_type, into, not_into = SPEC_ROUTE
    event_id = by_type.get(event_type)
    if event_id is None:
        problems.append(f"AC-3: no queue subscribes to {event_type}")
    else:
        arrived = {n for n, got in received.items() if event_id in got}
        if not into <= arrived or not_into in arrived:
            problems.append(f"AC-3: {event_type} reached {sorted(arrived)}; the spec wants {sorted(into)}, "
                            f"and not {not_into}")
    return problems


# ── AC-4 ──────────────────────────────────────────────────────────────────────────────────────────────────────


def check_redrive(aws, topology, queue=REDRIVE_QUEUE):
    q = next((q for q in topology["queues"] if q["name"] == queue), None)
    if q is None:
        return [f"AC-4: {queue} is not in topology.json"]
    urls = {_name(u): u for u in aws.queue_urls()}
    if queue not in urls or q["dlq"] not in urls:
        return [f"AC-4: {queue} or {q['dlq']} is missing"]
    event_id = str(uuid.uuid4())
    body, attributes = envelope(q["filter_types"][0], event_id)
    aws.send(urls[queue], body, attributes)
    for attempt in range(1, q["max_receive"] + 1):
        # A handler that fails at once: the message is visible again immediately (the queue's setting is kept).
        messages = [m for m in aws.receive(urls[queue], wait=5, visibility=0) if m["body"] == body]
        if not messages:
            return [f"AC-4: {queue}: receive {attempt} of {q['max_receive']} found no message"]
    if [m for m in aws.receive(urls[queue], wait=2, visibility=0) if m["body"] == body]:
        return [f"AC-4: {queue} still hands out the message after {q['max_receive']} receives"]
    moved = []
    for _ in range(5):
        moved = [m for m in aws.receive(urls[q["dlq"]], wait=2) if m["body"] == body]
        if moved:
            break
    if not moved:
        return [f"AC-4: after {q['max_receive']} failed receives the message is not in {q['dlq']}"]
    aws.delete(urls[q["dlq"]], [moved[0]["receipt"]])
    return []


# ── Output ────────────────────────────────────────────────────────────────────────────────────────────────────

CHECKS = [("AC-2 resources match topology.json", check_resources),
          ("AC-3 every type reaches exactly its queues", check_routing),
          ("AC-4 a message failing max_receive times is in its DLQ", check_redrive)]


def main(argv=None, connect=LocalStack):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--endpoint", required=True)
    parser.add_argument("--topology", default=TOPOLOGY)
    parser.add_argument("--summary", help="append the markdown report here (the job summary)")
    args = parser.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):  # a Windows console's code page has no ✅
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    topology = load_topology(args.topology)
    started = time.monotonic()
    lines, failed = ["#### Messaging on LocalStack (PLT-12)", ""], False
    try:
        aws = connect(args.endpoint)
        for title, check in CHECKS:
            problems = check(aws, topology)
            failed = failed or bool(problems)
            lines.append(f"- {'❌' if problems else '✅'} {title}")
            lines += [f"  - {p}" for p in problems]
    except AwsError as error:
        failed = True
        lines.append(f"- ❌ {error}")
    lines += ["", f"{time.monotonic() - started:.0f} s"]
    report = "\n".join(lines) + "\n"
    print(report)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(report + "\n")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
