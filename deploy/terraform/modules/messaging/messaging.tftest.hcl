# terraform test for the messaging module (PLT-12), offline: a mock AWS provider, the real topology.json.
# Run in this folder: terraform init && terraform test (deploy/ci/terraform-check.sh does it in CI).

mock_provider "aws" {}

variables {
  kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/data"
  region      = "eu-west-1"
  account_id  = "123456789012"
}

run "everything_in_the_contract_is_created" {
  command = plan

  assert {
    condition     = length(aws_sns_topic.topic) == 4 && length(aws_sqs_queue.queue) == 12
    error_message = "4 topics and 12 queues (10 consumer queues, sparta-jobs, sparta-results)"
  }
  assert {
    condition     = length(aws_sqs_queue.dlq) == 12 && length(aws_sqs_queue_redrive_allow_policy.dlq) == 12
    error_message = "every queue has its DLQ and the DLQ's redrive-allow policy"
  }
  assert {
    condition     = length(aws_sns_topic_subscription.subscription) == 10
    error_message = "every consumer queue, and only those, is subscribed"
  }
  assert {
    condition = alltrue([for name, q in output.topology.queues :
    aws_sqs_queue.dlq[name].name == "${name}-dlq"])
    error_message = "the DLQ of a queue is <queue>-dlq"
  }
}

run "queues_have_the_contracts_settings" {
  command = plan

  assert {
    condition = alltrue([for name, q in output.topology.queues :
      aws_sqs_queue.queue[name].visibility_timeout_seconds == q.visibility_sec &&
      aws_sqs_queue.queue[name].receive_wait_time_seconds == q.wait_sec &&
      aws_sqs_queue.queue[name].message_retention_seconds == q.retention_sec &&
      aws_sqs_queue.queue[name].max_message_size == q.max_message_bytes &&
    aws_sqs_queue.dlq[name].message_retention_seconds == q.dlq_retention_sec])
    error_message = "visibility, long polling, retention, size and DLQ retention come from topology.json"
  }
  assert {
    condition = (aws_sqs_queue.queue["sparta-jobs"].visibility_timeout_seconds == 900 &&
      aws_sqs_queue.queue["sparta-notification--video-events"].visibility_timeout_seconds == 300 &&
      aws_sqs_queue.queue["sparta-chat--video-events"].visibility_timeout_seconds == 60 &&
    aws_sqs_queue.queue["sparta-chat--video-events"].message_retention_seconds == 345600)
    error_message = "jobs 900 s, the new-video fan-out 300 s, others 60 s; 4 days' retention (AC-8)"
  }
  assert {
    condition = alltrue(concat(
      [for q in aws_sqs_queue.queue : !q.fifo_queue && q.kms_master_key_id == var.kms_key_arn],
      [for q in aws_sqs_queue.dlq : !q.fifo_queue && q.kms_master_key_id == var.kms_key_arn],
    [for t in aws_sns_topic.topic : !t.fifo_topic && t.kms_master_key_id == var.kms_key_arn]))
    error_message = "every topic and queue is standard and encrypted with the data key (AC-7)"
  }
}

run "a_failing_message_goes_to_its_own_dlq" {
  command = plan

  assert {
    condition = alltrue([for name, q in output.topology.queues :
      jsondecode(aws_sqs_queue.queue[name].redrive_policy).deadLetterTargetArn == output.dlq_arns[name] &&
    jsondecode(aws_sqs_queue.queue[name].redrive_policy).maxReceiveCount == q.max_receive])
    error_message = "each queue's redrive policy names its own DLQ, after max_receive receives"
  }
  assert {
    condition = jsondecode(aws_sqs_queue.queue["sparta-jobs"].redrive_policy) == {
      deadLetterTargetArn = "arn:aws:sqs:eu-west-1:123456789012:sparta-jobs-dlq"
      maxReceiveCount     = 5
    }
    error_message = "sparta-jobs: after 5 receives to sparta-jobs-dlq"
  }
  assert {
    condition = alltrue([for name, q in output.topology.queues :
      jsondecode(aws_sqs_queue_redrive_allow_policy.dlq[name].redrive_allow_policy) == {
        redrivePermission = "byQueue"
        sourceQueueArns   = [output.queue_arns[name]]
    }])
    error_message = "a DLQ lets only its own queue move messages back (PLT-17)"
  }
}

run "subscriptions_filter_on_type_with_raw_delivery" {
  command = plan

  assert {
    condition = alltrue([for name, s in aws_sns_topic_subscription.subscription :
      s.protocol == "sqs" && s.raw_message_delivery && s.filter_policy_scope == "MessageAttributes" &&
      s.endpoint == output.queue_arns[name] &&
      s.topic_arn == "arn:aws:sns:eu-west-1:123456789012:${output.topology.queues[name].topic}" &&
    jsondecode(s.filter_policy) == { type = output.topology.queues[name].filter_types }])
    error_message = "each consumer queue: its topic, raw delivery, the filter of topology.json on the type attribute"
  }
  assert {
    condition = jsondecode(aws_sns_topic_subscription.subscription["sparta-notification--video-events"].filter_policy) == {
      type = ["video.deleted", "video.published", "video.rejected", "video.upload_auto_deleted", "video.upload_completed"]
    }
    error_message = "Notification gets these five video events"
  }
  assert {
    condition = !contains(keys(aws_sns_topic_subscription.subscription), "sparta-jobs") && !contains(
    keys(aws_sns_topic_subscription.subscription), "sparta-results")
    error_message = "work queues are sent to directly, never subscribed"
  }
}

run "outputs_for_iam_keda_and_the_services" {
  command = plan

  assert {
    condition = output.topic_arns == {
      account    = "arn:aws:sns:eu-west-1:123456789012:sparta-account-events"
      chat       = "arn:aws:sns:eu-west-1:123456789012:sparta-chat-events"
      engagement = "arn:aws:sns:eu-west-1:123456789012:sparta-engagement-events"
      video      = "arn:aws:sns:eu-west-1:123456789012:sparta-video-events"
    }
    error_message = "topic ARNs by sender, built from region, account and name"
  }
  assert {
    condition = output.jobs_queue == {
      name = "sparta-jobs"
      arn  = "arn:aws:sqs:eu-west-1:123456789012:sparta-jobs"
    }
    error_message = "KEDA scales the Worker on sparta-jobs"
  }
  assert {
    condition     = output.queue_arns["sparta-results"] == "arn:aws:sqs:eu-west-1:123456789012:sparta-results"
    error_message = "queue ARNs by name"
  }
}

run "only_the_sender_publishes_to_its_topic" {
  command = plan

  assert {
    condition = alltrue([for name, t in output.topology.topics :
      jsondecode(aws_sns_topic_policy.topic[name].policy).Statement == [{
        Sid       = "SenderPublishes"
        Effect    = "Allow"
        Principal = { AWS = "arn:aws:iam::123456789012:root" }
        Action    = "sns:Publish"
        Resource  = "arn:aws:sns:eu-west-1:123456789012:${name}"
        Condition = { ArnEquals = { "aws:PrincipalArn" = "arn:aws:iam::123456789012:role/sparta-${t.sender}" } }
    }]])
    error_message = "each topic policy allows sns:Publish only to its sender's role"
  }
}

run "queues_accept_only_their_one_writer" {
  command = plan

  assert {
    condition = alltrue([for name, q in output.topology.queues :
      jsondecode(aws_sqs_queue_policy.queue[name].policy).Statement == [{
        Sid       = "TopicDelivers"
        Effect    = "Allow"
        Principal = { Service = "sns.amazonaws.com" }
        Action    = "sqs:SendMessage"
        Resource  = "arn:aws:sqs:eu-west-1:123456789012:${name}"
        Condition = { ArnEquals = { "aws:SourceArn" = "arn:aws:sns:eu-west-1:123456789012:${q.topic}" } }
    }] if q.topic != null])
    error_message = "a consumer queue takes SendMessage only from SNS for its own topic (AC-6)"
  }
  assert {
    condition = jsondecode(aws_sqs_queue_policy.queue["sparta-jobs"].policy).Statement == [{
      Sid       = "SenderSends"
      Effect    = "Allow"
      Principal = { AWS = "arn:aws:iam::123456789012:root" }
      Action    = "sqs:SendMessage"
      Resource  = "arn:aws:sqs:eu-west-1:123456789012:sparta-jobs"
      Condition = { ArnEquals = { "aws:PrincipalArn" = "arn:aws:iam::123456789012:role/sparta-video" } }
    }]
    error_message = "only Video's role sends to sparta-jobs"
  }
  assert {
    condition = (jsondecode(aws_sqs_queue_policy.queue["sparta-results"].policy).Statement[0].Condition.ArnEquals["aws:PrincipalArn"]
    == "arn:aws:iam::123456789012:role/sparta-worker")
    error_message = "only the Worker's role sends to sparta-results"
  }
}

run "each_role_gets_only_its_own_topics_and_queues" {
  command = plan

  assert {
    condition = { for s in output.iam_statements.video : s.sid => s.resources } == {
      Publish          = ["arn:aws:sns:eu-west-1:123456789012:sparta-video-events"]
      SendWork         = ["arn:aws:sqs:eu-west-1:123456789012:sparta-jobs"]
      Receive          = ["arn:aws:sqs:eu-west-1:123456789012:sparta-results", "arn:aws:sqs:eu-west-1:123456789012:sparta-video--account-events", "arn:aws:sqs:eu-west-1:123456789012:sparta-video--engagement-events"]
      MessagingDataKey = [var.kms_key_arn]
    }
    error_message = "Video publishes video events, sends jobs, receives results and its two consumer queues"
  }
  assert {
    condition = { for s in output.iam_statements.worker : s.sid => s.resources } == {
      SendWork         = ["arn:aws:sqs:eu-west-1:123456789012:sparta-results"]
      Receive          = ["arn:aws:sqs:eu-west-1:123456789012:sparta-jobs"]
      MessagingDataKey = [var.kms_key_arn]
    }
    error_message = "the Worker receives jobs and sends results, nothing else"
  }
  assert {
    condition = (!contains([for s in output.iam_statements.notification : s.sid], "Publish") &&
      length([for s in output.iam_statements.notification : s if s.sid == "Receive"][0].resources) == 4 &&
    join(",", [for s in output.iam_statements.notification : s if s.sid == "MessagingDataKey"][0].actions) == "kms:Decrypt")
    error_message = "Notification sends nothing: it receives its 4 queues and only decrypts"
  }
  assert {
    condition = output.iam_statements.keda == [{
      sid       = "JobsQueueDepth"
      actions   = ["sqs:GetQueueAttributes"]
      resources = ["arn:aws:sqs:eu-west-1:123456789012:sparta-jobs"]
      condition = []
    }]
    error_message = "KEDA may only read the jobs queue's attributes"
  }
  assert {
    condition = alltrue(flatten([for role, statements in output.iam_statements : [for s in statements :
    [for a in s.actions : !strcontains(a, "*")]]]))
    error_message = "no wildcard action, such as sqs:* or sns:* (AC-5)"
  }
  assert {
    condition     = keys(output.iam_statements) == ["account", "chat", "engagement", "keda", "notification", "video", "worker"]
    error_message = "the senders, the listeners and KEDA, nobody else"
  }
}

run "sns_and_sqs_use_the_data_key_only_for_these_resources" {
  command = plan

  assert {
    condition = (output.key_grants[0].service == "sns.amazonaws.com" &&
    output.key_grants[0].source_arns == sort(values(output.topic_arns)))
    error_message = "SNS may use the data key only for the 4 topics"
  }
  assert {
    condition = (output.key_grants[1].service == "sqs.amazonaws.com" &&
    output.key_grants[1].source_arns == sort(concat(values(output.queue_arns), values(output.dlq_arns))))
    error_message = "SQS may use the data key only for the 12 queues and 12 DLQs"
  }
}

run "the_account_id_is_checked" {
  command = plan

  variables {
    account_id = "not-an-account"
  }
  expect_failures = [var.account_id]
}
