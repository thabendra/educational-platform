# One IAM role per service and per platform tool (PLT-10 modules/iam, §8.5): least privilege, no access keys. EKS Pod
# Identity hands each role to exactly one Kubernetes service account. Every "*" resource below has a comment saying
# why AWS requires it (AC-6); the Load Balancer Controller uses its published policy, pinned (policies/).
# Topic, queue and their data-key statements come from PLT-12's messaging module through var.messaging_statements.

locals {
  arn     = "arn:${var.partition}"
  secrets = "${local.arn}:secretsmanager:${var.region}:${var.account_id}:secret"
  raw     = var.raw_bucket_arn
  media   = var.media_bucket_arn

  services = ["account", "video", "worker", "engagement", "chat", "notification", "gateway", "graphql", "web"]

  # Every service reads its own secrets sparta/<service>/* and decrypts with the data key.
  own_secrets = {
    for s in local.services : s => [{
      sid       = "OwnSecrets"
      actions   = ["secretsmanager:GetSecretValue"]
      resources = ["${local.secrets}:sparta/${s}/*"]
      condition = []
      }, {
      sid       = "DataKey"
      actions   = ["kms:Decrypt"]
      resources = [var.data_key_arn]
      condition = []
    }]
  }

  web_gateway_key = {
    sid       = "WebGatewayKey" # CR-27: the shared key between the web server and the gateway
    actions   = ["secretsmanager:GetSecretValue"]
    resources = ["${local.secrets}:sparta/shared/web-gateway-key-*"]
    condition = []
  }

  # Writing to an SSE-KMS bucket needs a data key from KMS.
  data_key_write = {
    sid       = "DataKeyWrite"
    actions   = ["kms:GenerateDataKey"]
    resources = [var.data_key_arn]
    condition = []
  }

  own = {
    account = concat(local.own_secrets.account, [{
      sid       = "SendEmail"
      actions   = ["ses:SendEmail", "ses:SendRawEmail"]
      resources = [var.ses_identity_arn, var.ses_configuration_set_arn]
      condition = []
    }])

    video = concat(local.own_secrets.video, [local.data_key_write, {
      sid = "RawUploads" # presigned uploads, cleanup of failed uploads
      actions = ["s3:PutObject", "s3:GetObject", "s3:DeleteObject", "s3:AbortMultipartUpload",
      "s3:ListMultipartUploadParts"]
      resources = ["${local.raw}/raw/*"]
      condition = []
      }, {
      sid       = "MediaDelete" # deleting a video removes its streams and thumbnails
      actions   = ["s3:DeleteObject"]
      resources = ["${local.media}/streams/*", "${local.media}/thumbnails/*"]
      condition = []
      }, {
      sid       = "MediaList"
      actions   = ["s3:ListBucket"]
      resources = [local.media]
      condition = [{ test = "StringLike", variable = "s3:prefix", values = ["streams/*", "thumbnails/*"] }]
      }, {
      sid       = "Invalidate"
      actions   = ["cloudfront:CreateInvalidation"]
      resources = [var.media_distribution_arn]
      condition = []
    }])

    # The Worker reads uploads and writes results; it can't delete from sparta-raw (AC-6).
    worker = concat(local.own_secrets.worker, [local.data_key_write, {
      sid       = "RawRead"
      actions   = ["s3:GetObject"]
      resources = ["${local.raw}/raw/*"]
      condition = []
      }, {
      # Without ListBucket S3 answers 403, not 404, for a missing key: the Worker must see a deleted upload as 404
      # (WRK-01 FR-PR-03, D81). Only the raw/ prefix.
      sid       = "RawList"
      actions   = ["s3:ListBucket"]
      resources = [local.raw]
      condition = [{ test = "StringLike", variable = "s3:prefix", values = ["raw/*"] }]
      }, {
      sid       = "MediaWrite"
      actions   = ["s3:PutObject"]
      resources = ["${local.media}/*"]
      condition = []
      }, {
      # The done marker (streams/{id}/master.m3u8, meta.json): a job delivered again reports DONE from it (WRK-01).
      sid       = "MediaReadStreams"
      actions   = ["s3:GetObject"]
      resources = ["${local.media}/streams/*"]
      condition = []
    }])

    engagement   = local.own_secrets.engagement
    chat         = local.own_secrets.chat
    notification = local.own_secrets.notification
    gateway      = concat(local.own_secrets.gateway, [local.web_gateway_key])
    graphql      = local.own_secrets.graphql
    web          = concat(local.own_secrets.web, [local.web_gateway_key]) # nothing else: it calls the backend through the gateway

    external-secrets = [{
      sid       = "SyncSecrets"
      actions   = ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]
      resources = concat(["${local.secrets}:sparta/*"], var.rds_master_secret_arns)
      condition = []
      }, {
      sid       = "DataKey"
      actions   = ["kms:Decrypt"]
      resources = [var.data_key_arn]
      condition = []
    }]

    # sqs:GetQueueAttributes on the jobs queue comes with PLT-12 (messaging_statements).
    keda = [{
      sid       = "ReadMetrics" # the aws-cloudwatch triggers (chat's open sockets, PLT-11)
      actions   = ["cloudwatch:GetMetricData"]
      resources = ["*"] # GetMetricData has no resource-level permissions and no namespace condition key
      condition = []
    }]

    otel-collector = [{
      sid       = "Traces"
      actions   = ["xray:PutTraceSegments", "xray:PutTelemetryRecords"]
      resources = ["*"] # X-Ray has no resource-level permissions for these actions
      condition = []
      }, {
      sid       = "Logs"
      actions   = ["logs:CreateLogStream", "logs:PutLogEvents", "logs:DescribeLogStreams"]
      resources = ["${local.arn}:logs:${var.region}:${var.account_id}:log-group:/sparta/*:*"]
      condition = []
      }, {
      sid       = "Metrics"
      actions   = ["cloudwatch:PutMetricData"]
      resources = ["*"] # PutMetricData has no resources; the namespace condition limits it to SPARTA, the namespace
      # of the collector's EMF metrics (PLT-08). EMF itself writes log events; this is for a direct PutMetricData.
      condition = [{ test = "StringEquals", variable = "cloudwatch:namespace", values = ["SPARTA"] }]
    }]

    cluster-autoscaler = [{
      sid = "Describe"
      actions = ["autoscaling:DescribeAutoScalingGroups", "autoscaling:DescribeAutoScalingInstances",
        "autoscaling:DescribeLaunchConfigurations", "autoscaling:DescribeScalingActivities", "autoscaling:DescribeTags",
        "ec2:DescribeImages", "ec2:DescribeInstanceTypes", "ec2:DescribeLaunchTemplateVersions",
      "ec2:GetInstanceTypesFromInstanceRequirements"]
      resources = ["*"] # Describe actions have no resource-level permissions
      condition = []
      }, {
      sid       = "DescribeNodegroups" # scale-from-zero reads the worker group's labels and taint
      actions   = ["eks:DescribeNodegroup"]
      resources = ["${local.arn}:eks:${var.region}:${var.account_id}:nodegroup/${var.cluster_name}/*/*"]
      condition = []
      }, {
      sid       = "Scale"
      actions   = ["autoscaling:SetDesiredCapacity", "autoscaling:TerminateInstanceInAutoScalingGroup"]
      resources = ["*"] # Auto Scaling group ARNs contain a random id; the tag condition limits it to this cluster
      condition = [{ test = "StringEquals", variable = "aws:ResourceTag/eks:cluster-name", values = [var.cluster_name] }]
    }]

    external-dns = [{
      sid       = "ChangeRecords"
      actions   = ["route53:ChangeResourceRecordSets", "route53:ListResourceRecordSets", "route53:ListTagsForResource"]
      resources = [var.zone_arn]
      condition = []
      }, {
      sid       = "ListZones"
      actions   = ["route53:ListHostedZones"]
      resources = ["*"] # listing zones has no resource-level permissions
      condition = []
    }]
  }

  statements = { for role, s in local.own : role => concat(s, lookup(var.messaging_statements, role, [])) }

  # A messaging statement for a role that doesn't exist would be dropped without a word.
  unknown_roles = setsubtract(keys(var.messaging_statements), keys(local.own))
}

# ── Roles: trusted by EKS Pod Identity in this account only.
data "aws_iam_policy_document" "assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }
  }
}

resource "aws_iam_role" "this" {
  for_each           = var.service_accounts
  name               = "sparta-${each.key}"
  description        = "SPARTA ${each.key} (${each.value.namespace}/${each.value.service_account}, Pod Identity)"
  assume_role_policy = data.aws_iam_policy_document.assume.json
}

data "aws_iam_policy_document" "role" {
  for_each = { for k, v in local.statements : k => v if length(v) > 0 }

  lifecycle {
    precondition {
      condition     = length(local.unknown_roles) == 0
      error_message = "messaging_statements names roles this module doesn't have: ${join(", ", sort(local.unknown_roles))}"
    }
  }

  dynamic "statement" {
    for_each = each.value
    content {
      sid       = statement.value.sid
      actions   = statement.value.actions
      resources = statement.value.resources
      dynamic "condition" {
        for_each = statement.value.condition
        content {
          test     = condition.value.test
          variable = condition.value.variable
          values   = condition.value.values
        }
      }
    }
  }
}

resource "aws_iam_role_policy" "this" {
  for_each = data.aws_iam_policy_document.role
  name     = "sparta-${each.key}"
  role     = aws_iam_role.this[each.key].id
  policy   = each.value.json
}

# The AWS Load Balancer Controller's published policy, copied unchanged at the version PLT-11 installs.
resource "aws_iam_role_policy" "aws_load_balancer_controller" {
  name   = "aws-load-balancer-controller-v3.8.0"
  role   = aws_iam_role.this["aws-load-balancer-controller"].id
  policy = file("${path.module}/policies/aws-load-balancer-controller-v3.8.0.json")
}

resource "aws_eks_pod_identity_association" "this" {
  for_each        = var.service_accounts
  cluster_name    = var.cluster_name
  namespace       = each.value.namespace
  service_account = each.value.service_account
  role_arn        = aws_iam_role.this[each.key].arn
}
