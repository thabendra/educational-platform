#!/usr/bin/env python3
"""The messaging topology of SPARTA (PLT-12): contracts/asyncapi/events.yaml -> Terraform's input.

    python deploy/ci/gen-messaging.py [--contract events.yaml] [--out topology.json] [--previous old topology.json]

Writes deploy/terraform/modules/messaging/topology.json, which the messaging module reads: every SNS topic with its
sender, and every SQS queue with its reader, sender, subscription filter, settings and dead-letter queue. The file is
generated, never edited by hand; CI fails when the committed one differs (AC-1).

From the contract's channels:
  - a topic is a channel with bindings.sns, its sender is x-sender;
  - a consumer queue is a channel with bindings.sqs and x-subscription (its topic and filter on `type`), its reader is
    x-consumer.service, its sender is the topic's;
  - a work queue is a channel with bindings.sqs, x-consumer and x-sender, and no subscription;
  - a queue's settings come from bindings.sqs, else from components.x-queue-defaults.

Fails (exit 1, every problem listed with the channel it is in) on a contract the queues can't be built from: a missing
sender or reader, a subscription to no topic, a filter that is empty, has more than 100 values (SNS takes 150 per
policy) or names a type its topic doesn't carry, a FIFO queue, a queue without its <queue>-dlq. And on a queue that
--previous has and this contract doesn't, unless x-retired-queues lists it with a retiredOn date (AC-9): a removed or
renamed queue is deleted with every message still in it. --previous defaults to the --out file being replaced; CI
passes main's.
"""
import argparse
import datetime
import json
import os
import sys

try:
    import yaml
except ImportError:
    sys.exit("gen-messaging.py needs PyYAML: python3 -m pip install pyyaml")

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
CONTRACT = os.path.join(ROOT, "contracts", "asyncapi", "events.yaml")
OUT = os.path.join(ROOT, "deploy", "terraform", "modules", "messaging", "topology.json")
MAX_FILTER_VALUES = 100          # an early warning: SNS allows 150 values in one filter policy

# x-queue-defaults key -> topology key
DEFAULTS = {"visibilityTimeoutSec": "visibility_sec", "longPollingSec": "wait_sec", "maxReceiveCount": "max_receive",
            "retentionSec": "retention_sec", "dlqRetentionSec": "dlq_retention_sec",
            "maxMessageBytes": "max_message_bytes"}


class ContractError(Exception):
    """Every problem of the contract, one per line."""


def _date(value):
    if isinstance(value, datetime.date):
        return True
    try:
        datetime.date.fromisoformat(str(value))
        return True
    except ValueError:
        return False


def _message_names(doc, channel):
    """The message types a channel carries: its messages' $refs into components.messages, by their name."""
    messages = (doc.get("components") or {}).get("messages") or {}
    names = []
    for ref in (channel.get("messages") or {}).values():
        key = str((ref or {}).get("$ref", "")).rsplit("/", 1)[-1]
        if key in messages:
            names.append(messages[key].get("name", key))
    return names


def topology(doc):
    """{"topics": [...], "queues": [...]} of a parsed events.yaml; raises ContractError listing every problem."""
    problems = []
    channels = doc.get("channels") or {}
    defaults = (doc.get("components") or {}).get("x-queue-defaults") or {}

    topics = {}                                                     # name -> {name, sender, types}
    for key, channel in channels.items():
        sns = (channel.get("bindings") or {}).get("sns")
        if sns is None:
            continue
        name = channel.get("address")
        sender = channel.get("x-sender")
        if not sender:
            problems.append(f"{key}: a topic needs x-sender (the service that publishes to it)")
        elif name != f"sparta-{sender}-events":
            problems.append(f"{key}: topic {name} of x-sender {sender} must be called sparta-{sender}-events")
        if sns.get("name") not in (None, name):
            problems.append(f"{key}: bindings.sns.name {sns.get('name')} is not the address {name}")
        topics[name] = {"name": name, "sender": sender, "types": set(_message_names(doc, channel))}

    queues = []
    for key, channel in channels.items():
        sqs = (channel.get("bindings") or {}).get("sqs")
        if sqs is None:
            continue
        queue = sqs.get("queue") or {}
        dlq = sqs.get("deadLetterQueue") or {}
        name = channel.get("address")
        consumer = (channel.get("x-consumer") or {}).get("service")
        subscription = channel.get("x-subscription")
        if not consumer:
            problems.append(f"{key}: queue {name} needs x-consumer.service (the service that reads it)")
        if queue.get("name") not in (None, name):
            problems.append(f"{key}: bindings.sqs.queue.name {queue.get('name')} is not the address {name}")
        if queue.get("fifoQueue") or dlq.get("fifoQueue"):
            problems.append(f"{key}: queue {name} is FIFO; SPARTA's queues are standard (§7.1)")
        dlq_name = dlq.get("name")
        redrive = ((queue.get("redrivePolicy") or {}).get("deadLetterQueue") or {}).get("name")
        if dlq_name != f"{name}-dlq" or redrive != dlq_name:
            problems.append(f"{key}: queue {name} needs its dead-letter queue {name}-dlq in deadLetterQueue and "
                            f"redrivePolicy (has {dlq_name!r} and {redrive!r})")

        topic, sender, filter_types = None, channel.get("x-sender"), []
        if subscription is not None:
            topic = subscription.get("topic")
            if sender:
                problems.append(f"{key}: a consumer queue's sender is its topic's; remove x-sender")
            if topic not in topics:
                problems.append(f"{key}: queue {name} is subscribed to {topic}, which is not a topic here")
                sender = None
            else:
                sender = topics[topic]["sender"]
            if subscription.get("rawMessageDelivery") is not True:
                problems.append(f"{key}: the subscription needs rawMessageDelivery: true (listeners read the Envelope)")
            policy = subscription.get("filterPolicy") or {}
            filter_types = sorted(policy.get("type") or [])
            if set(policy) != {"type"} or not filter_types:
                problems.append(f"{key}: the filter policy must list the event types it lets through under `type`")
            if len(filter_types) > MAX_FILTER_VALUES:
                problems.append(f"{key}: {len(filter_types)} filter values, more than {MAX_FILTER_VALUES} "
                                f"(SNS takes 150 per policy): split the queue")
            if topic in topics:
                unknown = [t for t in filter_types if t not in topics[topic]["types"]]
                if unknown:
                    problems.append(f"{key}: the filter lets through {', '.join(unknown)}, which {topic} doesn't carry")
        elif not sender:
            problems.append(f"{key}: work queue {name} needs x-sender (the service that sends to it)")

        settings = {
            "visibility_sec": queue.get("visibilityTimeout"),
            "wait_sec": queue.get("receiveMessageWaitTime"),
            "max_receive": (queue.get("redrivePolicy") or {}).get("maxReceiveCount"),
            "retention_sec": queue.get("messageRetentionPeriod"),
            "dlq_retention_sec": dlq.get("messageRetentionPeriod"),
            "max_message_bytes": queue.get("maximumMessageSize"),
        }
        for default_key, setting in DEFAULTS.items():
            if settings[setting] is None:
                settings[setting] = defaults.get(default_key)
            if not isinstance(settings[setting], int) or isinstance(settings[setting], bool) or settings[setting] < 0:
                problems.append(f"{key}: queue {name} has no {setting} (bindings.sqs or x-queue-defaults."
                                f"{default_key})")
        queues.append({"name": name, "consumer": consumer, "sender": sender, "topic": topic,
                       "filter_types": filter_types, **settings, "dlq": dlq_name})

    if problems:
        raise ContractError("\n".join(problems))
    return {
        "topics": [{"name": t["name"], "sender": t["sender"]} for t in sorted(topics.values(), key=lambda t: t["name"])],
        "queues": sorted(queues, key=lambda q: q["name"]),
    }


def removed_queues(doc, new, previous):
    """Problems for queues of `previous` that `new` doesn't have and x-retired-queues doesn't list with a date."""
    retired = {e.get("name"): e for e in (doc.get("x-retired-queues") or []) if isinstance(e, dict)}
    have = {q["name"] for q in new["queues"]}
    problems = []
    for queue in sorted(q["name"] for q in (previous or {}).get("queues") or []):
        if queue in have:
            continue
        entry = retired.get(queue)
        if entry is None:
            problems.append(f"queue {queue} is gone from the contract: a removed or renamed queue is deleted with "
                            f"every message in it. Empty it, then list it in x-retired-queues with retiredOn")
        elif not _date(entry.get("retiredOn")):
            problems.append(f"queue {queue}: its x-retired-queues entry needs a retiredOn date")
    return problems


def render(result):
    """The file's text: the same contract always gives the same bytes."""
    return json.dumps(result, indent=2, ensure_ascii=False) + "\n"


def load_yaml(path):
    with open(path, encoding="utf-8") as file:
        return yaml.safe_load(file) or {}


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--contract", default=CONTRACT, help="events.yaml (default: this repo's)")
    parser.add_argument("--out", default=OUT, help="the file to write (default: the messaging module's topology.json)")
    parser.add_argument("--previous", help="the topology this one replaces (default: --out, if it exists)")
    args = parser.parse_args(argv)

    doc = load_yaml(args.contract)
    previous_path = args.previous or args.out
    previous = None
    if os.path.exists(previous_path):
        with open(previous_path, encoding="utf-8") as file:
            previous = json.load(file)
    try:
        result = topology(doc)
    except ContractError as e:
        sys.stderr.write(f"gen-messaging.py: {args.contract} can't be turned into queues:\n{e}\n")
        return 1
    problems = removed_queues(doc, result, previous)
    if problems:
        sys.stderr.write("gen-messaging.py: " + "\n".join(problems) + "\n")
        return 1
    with open(args.out, "w", encoding="utf-8", newline="\n") as out:
        out.write(render(result))
    print(f"{len(result['topics'])} topics, {len(result['queues'])} queues -> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
