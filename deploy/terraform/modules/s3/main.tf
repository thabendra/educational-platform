# The two SPARTA buckets (PLT-10, §8.11), the same code on AWS and on LocalStack (envs/local):
#   raw    uploads (raw/{videoId}/...): browser PUT with presigned URLs, CORS, no versioning
#   media  streams/ and thumbnails/: versioned, old versions kept 7 days (A-26), read only through CloudFront (OAC)
# Both: Block Public Access, owner-enforced objects, KMS encryption, TLS-only access, unfinished uploads removed.

locals {
  buckets = { raw = var.raw_bucket, media = var.media_bucket }
}

resource "aws_s3_bucket" "raw" {
  bucket        = var.raw_bucket
  force_destroy = var.force_destroy

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_s3_bucket" "media" {
  bucket        = var.media_bucket
  force_destroy = var.force_destroy

  lifecycle {
    prevent_destroy = true
  }
}

locals {
  ids  = { raw = aws_s3_bucket.raw.id, media = aws_s3_bucket.media.id }
  arns = { raw = aws_s3_bucket.raw.arn, media = aws_s3_bucket.media.arn }
}

resource "aws_s3_bucket_public_access_block" "this" {
  for_each                = local.buckets
  bucket                  = local.ids[each.key]
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  for_each = local.buckets
  bucket   = local.ids[each.key]
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "this" {
  for_each = local.buckets
  bucket   = local.ids[each.key]
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.kms_key_arn
    }
    bucket_key_enabled = true # one KMS call per bucket key, not per object
  }
}

resource "aws_s3_bucket_versioning" "media" {
  bucket = aws_s3_bucket.media.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "raw" {
  bucket = aws_s3_bucket.raw.id
  rule {
    id     = "abort-multipart"
    status = "Enabled"
    filter {}
    abort_incomplete_multipart_upload {
      days_after_initiation = var.multipart_abort_days
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "media" {
  bucket = aws_s3_bucket.media.id
  rule {
    id     = "abort-multipart-and-old-versions"
    status = "Enabled"
    filter {}
    abort_incomplete_multipart_upload {
      days_after_initiation = var.multipart_abort_days
    }
    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_version_days
    }
  }

  dynamic "rule" {
    for_each = var.enable_intelligent_tiering ? [1] : []
    content {
      id     = "streams-intelligent-tiering"
      status = "Enabled"
      filter {
        prefix = "streams/"
      }
      transition {
        days          = 0
        storage_class = "INTELLIGENT_TIERING"
      }
    }
  }

  depends_on = [aws_s3_bucket_versioning.media]
}

# Browser uploads with presigned URLs (§5.1): PUT from the web app; the ETag of each part is read by the browser.
resource "aws_s3_bucket_cors_configuration" "raw" {
  bucket = aws_s3_bucket.raw.id
  cors_rule {
    allowed_methods = ["PUT"]
    allowed_origins = var.cors_origins
    allowed_headers = ["*"] # the presigned URL fixes what is signed; the browser adds Content-Type and checksums
    expose_headers  = ["ETag"]
    max_age_seconds = 3600
  }
}

# ── Bucket policies: no request without TLS; the media bucket is read only by its CloudFront distribution.
data "aws_iam_policy_document" "bucket" {
  for_each = local.buckets

  statement {
    sid       = "TlsOnly"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [local.arns[each.key], "${local.arns[each.key]}/*"]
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

  dynamic "statement" {
    for_each = each.key == "media" && var.media_distribution_arn != null ? [1] : []
    content {
      sid       = "CloudFrontReads"
      actions   = ["s3:GetObject"]
      resources = ["${local.arns.media}/*"]
      principals {
        type        = "Service"
        identifiers = ["cloudfront.amazonaws.com"]
      }
      condition {
        test     = "StringEquals"
        variable = "AWS:SourceArn"
        values   = [var.media_distribution_arn]
      }
    }
  }
}

resource "aws_s3_bucket_policy" "this" {
  for_each = local.buckets
  bucket   = local.ids[each.key]
  policy   = data.aws_iam_policy_document.bucket[each.key].json

  depends_on = [aws_s3_bucket_public_access_block.this]
}
