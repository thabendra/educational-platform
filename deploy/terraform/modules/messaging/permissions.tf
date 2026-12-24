# Who may publish, send and receive (PLT-12): least privilege, one direction each, all from topology.json.
#
#   topic policy          sns:Publish only by the topic's sender role
#   consumer queue policy sqs:SendMessage only by SNS, for its own topic (aws:SourceArn)
#   work queue policy     sqs:SendMessage only by its sender role (Video → sparta-jobs, Worker → sparta-results)
#   iam_statements        each role's own statements, for PLT-10's iam module (output; the roles live there)
#   key_grants            SNS and SQS may use the data key for these topics and queues only (output, for modules/kms)
#
# Role ARNs are built from the account and the role name sparta-<role> (PLT-10's naming), so this module never
# reads the iam module and the two don't form a cycle. Resource policies name the account as principal and the role
# in an aws:PrincipalArn condition: SNS and SQS refuse a policy whose principal doesn't exist yet, and the roles are
# created by another module. LocalStack doesn't enforce any of this; deploy/ci/plan-summary.py checks it in the AWS
# plan (AC-5, AC-6, AC-7).

locals {
  account_root = "arn:aws:iam::${var.account_id}:root"
  work         = { for name, q in local.queues : name => q if q.topic == null }
  jobs         = one([for name, q in local.work : name if q.consumer == "worker"])

  publishes = { for role in distinct([for t in local.topics : t.sender]) :
  role => sort([for name, t in local.topics : name if t.sender == role]) }
  sends = { for role in distinct([for q in local.work : q.sender]) :
  role => sort([for name, q in local.work : name if q.sender == role]) }
  receives = { for role in distinct([for q in local.queues : q.consumer]) :
  role => sort([for name, q in local.queues : name if q.consumer == role]) }

  roles     = sort(distinct(concat(keys(local.publishes), keys(local.sends), keys(local.receives))))
  role_arns = { for role in local.roles : role => "arn:aws:iam::${var.account_id}:role/sparta-${role}" }
  senders   = distinct(concat(keys(local.publishes), keys(local.sends)))

  # Publishing to an encrypted topic and sending to an encrypted queue need a data key; receiving needs Decrypt.
  iam_statements = merge({ for role in local.roles : role => concat(
    contains(keys(local.publishes), role) ? [{
      sid       = "Publish"
      actions   = ["sns:Publish"]
      resources = [for t in local.publishes[role] : local.topic_arns[t]]
      condition = []
    }] : [],
    contains(keys(local.sends), role) ? [{
      sid       = "SendWork"
      actions   = ["sqs:SendMessage"]
      resources = [for q in local.sends[role] : local.queue_arns[q]]
      condition = []
    }] : [],
    contains(keys(local.receives), role) ? [{
      sid       = "Receive"
      actions   = ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes"]
      resources = [for q in local.receives[role] : local.queue_arns[q]]
      condition = []
    }] : [],
    [{
      sid       = "MessagingDataKey"
      actions   = contains(local.senders, role) ? ["kms:Decrypt", "kms:GenerateDataKey"] : ["kms:Decrypt"]
      resources = [var.kms_key_arn]
      condition = []
    }],
    ) }, {
    keda = [{
      sid       = "JobsQueueDepth" # the Worker's scaler counts the jobs queue's messages (PLT-11)
      actions   = ["sqs:GetQueueAttributes"]
      resources = [local.queue_arns[local.jobs]]
      condition = []
    }]
  })

  # The one writer of each queue: SNS for its topic (consumer queue), or the sender's role (work queue).
  queue_writers = { for name, q in local.queues : name => q.topic != null ? {
    sid            = "TopicDelivers"
    principal_type = "Service"
    principal      = "sns.amazonaws.com"
    key            = "aws:SourceArn"
    arn            = local.topic_arns[q.topic]
    } : {
    sid            = "SenderSends"
    principal_type = "AWS"
    principal      = local.account_root
    key            = "aws:PrincipalArn"
    arn            = local.role_arns[q.sender]
  } }

  key_grants = [{
    service     = "sns.amazonaws.com" # delivering into the encrypted consumer queues
    source_arns = sort(values(local.topic_arns))
    }, {
    service     = "sqs.amazonaws.com"
    source_arns = sort(concat(values(local.queue_arns), values(local.dlq_arns)))
  }]
}

resource "aws_sns_topic_policy" "topic" {
  for_each = local.topics

  arn = aws_sns_topic.topic[each.key].arn
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "SenderPublishes"
      Effect    = "Allow"
      Principal = { AWS = local.account_root }
      Action    = "sns:Publish"
      Resource  = local.topic_arns[each.key]
      Condition = { ArnEquals = { "aws:PrincipalArn" = local.role_arns[each.value.sender] } }
    }]
  })
}

resource "aws_sqs_queue_policy" "queue" {
  for_each = local.queues

  queue_url = aws_sqs_queue.queue[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = local.queue_writers[each.key].sid
      Effect    = "Allow"
      Principal = { (local.queue_writers[each.key].principal_type) = local.queue_writers[each.key].principal }
      Action    = "sqs:SendMessage"
      Resource  = local.queue_arns[each.key]
      Condition = { ArnEquals = { (local.queue_writers[each.key].key) = local.queue_writers[each.key].arn } }
    }]
  })
}
