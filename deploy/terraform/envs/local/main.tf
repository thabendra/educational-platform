# The base LocalStack resources (PLT-02 step 7), applied with tflocal by deploy/local/scripts/up.sh.
# tflocal points the AWS provider at LocalStack (http://localhost:4566) with the fake key test/test;
# no real AWS resource is ever created (CR-01). Shared modules: s3 (PLT-10), messaging (PLT-12).

terraform {
  required_version = ">= 1.17.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0" # exact; .terraform.lock.hcl (committed, PLT-10) pins the checksums
    }
  }
  # Local state next to this file; git ignores it. LocalStack keeps no data (PERSISTENCE=0), so the
  # state only speeds up the next apply, which recreates whatever LocalStack lost.
  backend "local" {}
}

provider "aws" {
  region = var.region
}

variable "region" {
  type    = string
  default = "eu-west-1"
}

# Uploads land here first (raw), the Worker writes the processed files to media. The same bucket rules as on AWS
# (PLT-10 shared module); off here: Intelligent-Tiering (LocalStack keeps no storage classes) and the CloudFront
# read policy (no CloudFront locally). kms and ses stay local-only: the kms module's prevent_destroy and account
# policy don't fit a throwaway LocalStack, and local mail uses one test sender, not a domain with DKIM.
module "s3" {
  source                     = "../../modules/s3"
  raw_bucket                 = "sparta-raw"
  media_bucket               = "sparta-media"
  kms_key_arn                = aws_kms_key.sparta.arn
  cors_origins               = ["http://localhost:3000"] # the web app in development (W00-01)
  force_destroy              = true
  enable_intelligent_tiering = false
}

# The buckets were plain resources before PLT-10: keep them, don't recreate them.
moved {
  from = aws_s3_bucket.raw
  to   = module.s3.aws_s3_bucket.raw
}

moved {
  from = aws_s3_bucket.media
  to   = module.s3.aws_s3_bucket.media
}

# Every topic, queue, subscription and DLQ, the same as on AWS (PLT-12): LocalStack's account and the local key.
# Their policies are created too, but LocalStack enforces none of them, and there are no IAM roles or kms module here
# for the iam_statements and key_grants outputs: the AWS plan checks those. LocalStack keeps no data, so after a
# restart the next apply finds the queues gone and creates them again (prevent_destroy only stops a delete).
module "messaging" {
  source      = "../../modules/messaging"
  kms_key_arn = aws_kms_key.sparta.arn
  region      = var.region
  account_id  = "000000000000" # LocalStack's account
}

# The sender address of every SPARTA email. LocalStack marks it verified at once.
resource "aws_ses_email_identity" "sender" {
  email = "no-reply@sparta.test"
}

resource "aws_kms_key" "sparta" {
  description             = "SPARTA local key"
  deletion_window_in_days = 7
}

resource "aws_kms_alias" "sparta" {
  name          = "alias/sparta-local"
  target_key_id = aws_kms_key.sparta.key_id
}

output "buckets" {
  value = [module.s3.raw_bucket, module.s3.media_bucket]
}

output "ses_sender" {
  value = aws_ses_email_identity.sender.email
}

output "queue_urls" {
  value = module.messaging.queue_urls
}

output "kms_alias" {
  value = aws_kms_alias.sparta.name
}
