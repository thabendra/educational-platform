# Logs and traces on AWS (PLT-10 modules/observability): one log group per service (/sparta/<service>, logs key,
# 30 days) for the collector (its role is in modules/iam), an X-Ray group for SPARTA's traces, and the bucket for
# the ALB access logs (30 days). VPC flow logs are in modules/network; CloudTrail's free 90-day event history covers
# management events, so no trail is created. Alarms and dashboards are PLT-17.

variable "account_id" {
  description = "AWS account id (the log bucket name)"
  type        = string
}

variable "partition" {
  type = string
}

variable "logs_key_arn" {
  description = "KMS key of the log groups"
  type        = string
}

variable "services" {
  description = "Services with a log group /sparta/<service>"
  type        = list(string)
  default     = ["account", "video", "worker", "engagement", "chat", "notification", "gateway", "graphql", "web"]
}

variable "retention_days" {
  description = "How long service logs and ALB access logs are kept"
  type        = number
  default     = 30
}

variable "elb_log_account_id" {
  description = "The Elastic Load Balancing account of the region that writes access logs (eu-west-1: 156460612806)"
  type        = string
  default     = "156460612806"
}

resource "aws_cloudwatch_log_group" "service" {
  for_each          = toset(var.services)
  name              = "/sparta/${each.key}"
  retention_in_days = var.retention_days
  kms_key_id        = var.logs_key_arn
}

resource "aws_xray_group" "sparta" {
  group_name        = "sparta"
  filter_expression = "service(\"*\")"

  insights_configuration {
    insights_enabled = true
  }
}

# ── ALB access logs. The ALB can only write to a bucket with S3-managed encryption (not KMS): accepted for trivy
#    on the encryption configuration below.
resource "aws_s3_bucket" "alb_logs" {
  bucket = "sparta-alb-logs-${var.account_id}"
}

resource "aws_s3_bucket_public_access_block" "alb_logs" {
  bucket                  = aws_s3_bucket.alb_logs.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "alb_logs" {
  bucket = aws_s3_bucket.alb_logs.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

# Accepted (trivy): SSE-S3, not a KMS key; ALB access logs can only be written to SSE-S3 buckets.
#trivy:ignore:AWS-0132:exp:2027-06-30
resource "aws_s3_bucket_server_side_encryption_configuration" "alb_logs" {
  bucket = aws_s3_bucket.alb_logs.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "alb_logs" {
  bucket = aws_s3_bucket.alb_logs.id
  rule {
    id     = "expire"
    status = "Enabled"
    filter {}
    expiration {
      days = var.retention_days
    }
  }
}

data "aws_iam_policy_document" "alb_logs" {
  statement {
    sid       = "ElbWrites"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.alb_logs.arn}/AWSLogs/${var.account_id}/*"]
    principals {
      type        = "AWS"
      identifiers = ["arn:${var.partition}:iam::${var.elb_log_account_id}:root"]
    }
  }
  statement {
    sid       = "TlsOnly"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.alb_logs.arn, "${aws_s3_bucket.alb_logs.arn}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "alb_logs" {
  bucket = aws_s3_bucket.alb_logs.id
  policy = data.aws_iam_policy_document.alb_logs.json

  depends_on = [aws_s3_bucket_public_access_block.alb_logs]
}

output "alb_logs_bucket" {
  description = "For the Ingress annotation access_logs.s3.bucket (PLT-11, W00-08)"
  value       = aws_s3_bucket.alb_logs.bucket
}
