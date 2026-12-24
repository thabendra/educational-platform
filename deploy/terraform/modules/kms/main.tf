# The two SPARTA keys (PLT-10, §8.14 / NFR-SE-02): data (RDS, Redis, S3, SQS, SNS, Secrets Manager) and logs
# (CloudWatch Logs). Yearly rotation; prevent_destroy, so even a real apply can't delete them by mistake.

locals {
  root = "arn:${var.partition}:iam::${var.account_id}:root"
}

# The account administers both keys; IAM policies (one Pod Identity role per service, modules/iam) then grant their
# use. Resource "*" is how a key policy names its own key: AWS requires it.
data "aws_iam_policy_document" "admin" {
  statement {
    sid       = "AccountAdministers"
    actions   = ["kms:*"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [local.root]
    }
  }
}

# The data key: as above, plus the AWS services in data_key_service_grants (SNS delivering into encrypted queues,
# PLT-12), each only for the topics and queues it lists (aws:SourceArn).
data "aws_iam_policy_document" "data" {
  source_policy_documents = [data.aws_iam_policy_document.admin.json]

  dynamic "statement" {
    for_each = var.data_key_service_grants
    content {
      sid       = "ServiceUse${title(split(".", statement.value.service)[0])}"
      actions   = ["kms:GenerateDataKey*", "kms:Decrypt"]
      resources = ["*"]
      principals {
        type        = "Service"
        identifiers = [statement.value.service]
      }
      condition {
        test     = "ArnEquals"
        variable = "aws:SourceArn"
        values   = statement.value.source_arns
      }
    }
  }
}

# The logs key: as above, plus CloudWatch Logs may use the key, but only for log groups of this account and region.
data "aws_iam_policy_document" "logs" {
  source_policy_documents = [data.aws_iam_policy_document.admin.json]

  statement {
    sid       = "CloudWatchLogsUse"
    actions   = ["kms:Encrypt*", "kms:Decrypt*", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:Describe*"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["logs.${var.region}.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "kms:EncryptionContext:aws:logs:arn"
      values   = ["arn:${var.partition}:logs:${var.region}:${var.account_id}:log-group:*"]
    }
  }
}

resource "aws_kms_key" "data" {
  description             = "SPARTA data: RDS, Redis, S3, SQS, SNS, Secrets Manager"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy                  = data.aws_iam_policy_document.data.json

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_kms_alias" "data" {
  name          = "alias/sparta-data"
  target_key_id = aws_kms_key.data.key_id
}

resource "aws_kms_key" "logs" {
  description             = "SPARTA logs: CloudWatch Logs"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy                  = data.aws_iam_policy_document.logs.json

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_kms_alias" "logs" {
  name          = "alias/sparta-logs"
  target_key_id = aws_kms_key.logs.key_id
}
