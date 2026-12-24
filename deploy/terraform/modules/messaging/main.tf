# SPARTA's topics and queues (PLT-12), all from topology.json, which deploy/ci/gen-messaging.py makes from
# contracts/asyncapi/events.yaml: never edit it or add a topic or queue here by hand.
#
# Per topic: a standard SNS topic. Per queue: its dead-letter queue <queue>-dlq, the queue with its redrive policy,
# and the DLQ's redrive-allow policy (only its own queue may move messages back, PLT-17). Per consumer queue: the
# subscription to its sender's topic, raw delivery, filtered on the `type` message attribute. Everything is
# encrypted with the data key. Who may publish, send and receive (topic, queue and key policies, IAM): permissions.tf.
#
# Every resource is keyed by its name, so a new queue in the contract adds only that queue. Queues and DLQs can't be
# destroyed by a plan (prevent_destroy): a deleted queue loses every message in it. To retire one, see README.md.

locals {
  topology = jsondecode(file("${path.module}/topology.json"))
  topics   = { for t in local.topology.topics : t.name => t }
  queues   = { for q in local.topology.queues : q.name => q }
  consumer = { for name, q in local.queues : name => q if q.topic != null }

  # The same ARNs the services build from region, account and name (A1): known in an offline plan.
  topic_arns = { for name, t in local.topics : name => "arn:aws:sns:${var.region}:${var.account_id}:${name}" }
  queue_arns = { for name, q in local.queues : name => "arn:aws:sqs:${var.region}:${var.account_id}:${name}" }
  dlq_arns   = { for name, q in local.queues : name => "arn:aws:sqs:${var.region}:${var.account_id}:${q.dlq}" }
}

resource "aws_sns_topic" "topic" {
  for_each = local.topics

  name              = each.key
  fifo_topic        = false # §7.1: standard, never FIFO
  kms_master_key_id = var.kms_key_arn
}

resource "aws_sqs_queue" "dlq" {
  for_each = local.queues

  name                              = each.value.dlq
  fifo_queue                        = false
  message_retention_seconds         = each.value.dlq_retention_sec
  max_message_size                  = each.value.max_message_bytes
  kms_master_key_id                 = var.kms_key_arn
  kms_data_key_reuse_period_seconds = 300

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_sqs_queue" "queue" {
  for_each = local.queues

  name                              = each.key
  fifo_queue                        = false
  visibility_timeout_seconds        = each.value.visibility_sec
  receive_wait_time_seconds         = each.value.wait_sec
  message_retention_seconds         = each.value.retention_sec
  max_message_size                  = each.value.max_message_bytes
  kms_master_key_id                 = var.kms_key_arn
  kms_data_key_reuse_period_seconds = 300
  redrive_policy = jsonencode({
    deadLetterTargetArn = local.dlq_arns[each.key]
    maxReceiveCount     = each.value.max_receive
  })

  # The redrive policy names its DLQ by the built ARN, so the DLQ must exist first.
  depends_on = [aws_sqs_queue.dlq]

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_sqs_queue_redrive_allow_policy" "dlq" {
  for_each = local.queues

  queue_url = aws_sqs_queue.dlq[each.key].id
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [local.queue_arns[each.key]]
  })

  depends_on = [aws_sqs_queue.queue]
}

resource "aws_sns_topic_subscription" "subscription" {
  for_each = local.consumer

  topic_arn            = local.topic_arns[each.value.topic]
  protocol             = "sqs"
  endpoint             = local.queue_arns[each.key]
  raw_message_delivery = true                # the queue gets the Envelope itself, with its message attributes
  filter_policy_scope  = "MessageAttributes" # PLT-04's relay sets the type attribute
  filter_policy        = jsonencode({ type = each.value.filter_types })

  # The queue policy first, so SNS's first delivery isn't refused.
  depends_on = [aws_sns_topic.topic, aws_sqs_queue_policy.queue]
}
