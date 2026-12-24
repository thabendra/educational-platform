output "topic_arns" {
  description = "sender service => its topic's ARN"
  value       = { for name, t in local.topics : t.sender => local.topic_arns[name] }
}

output "queue_arns" {
  description = "queue name => ARN"
  value       = local.queue_arns
}

output "dlq_arns" {
  description = "queue name => its dead-letter queue's ARN"
  value       = local.dlq_arns
}

output "queue_urls" {
  description = "queue name => URL (services build their own from region, account and name; this is for Terraform)"
  value       = { for name, q in aws_sqs_queue.queue : name => q.url }
}

output "jobs_queue" {
  description = "The work queue the Worker reads, for KEDA's scaler (PLT-11): name and ARN"
  value = one([for name, q in local.queues : {
    name = name
    arn  = local.queue_arns[name]
  } if q.topic == null && q.consumer == "worker"])
}

output "topology" {
  description = "topology.json as read (topics, queues with consumer, sender, topic), for the permissions"
  value = {
    topics = local.topics
    queues = local.queues
  }
}

output "iam_statements" {
  description = "role => its messaging statements {sid, actions, resources, condition}, for the iam module's messaging_statements (KEDA included)"
  value       = local.iam_statements
}

output "key_grants" {
  description = "[{service, source_arns}]: the services that may use the data key, and for which topics and queues (modules/kms)"
  value       = local.key_grants
}
