variable "raw_bucket" {
  description = "Uploads bucket: sparta-raw-<account id> on AWS, sparta-raw locally"
  type        = string
}

variable "media_bucket" {
  description = "Streams and thumbnails bucket: sparta-media-<account id> on AWS, sparta-media locally"
  type        = string
}

variable "kms_key_arn" {
  description = "KMS key for encryption at rest (the data key on AWS)"
  type        = string
}

variable "cors_origins" {
  description = "Origins allowed to PUT to the raw bucket with presigned URLs (https://app.<domain> on AWS)"
  type        = list(string)
}

variable "cloudfront_reads" {
  description = "Let the media distribution read the media bucket (OAC); off in envs/local. A plain switch, known at plan time, so the policy statement shows in the offline plan (AC-9); the ARN itself is only known after apply"
  type        = bool
  default     = false
}

variable "media_distribution_arn" {
  description = "The media CloudFront distribution, the only reader of the media bucket; required when cloudfront_reads is on"
  type        = string
  default     = null

  validation {
    condition     = !var.cloudfront_reads || var.media_distribution_arn != null
    error_message = "cloudfront_reads needs media_distribution_arn."
  }
}

variable "force_destroy" {
  description = "Let Terraform delete non-empty buckets: only for throwaway LocalStack buckets"
  type        = bool
  default     = false
}

variable "multipart_abort_days" {
  description = "Unfinished multipart uploads are removed after this many days"
  type        = number
  default     = 1
}

variable "noncurrent_version_days" {
  description = "Old versions of media objects are kept this many days (A-26)"
  type        = number
  default     = 7
}

# Rules LocalStack may not support are switches: off in envs/local, listed in the README.
variable "enable_intelligent_tiering" {
  description = "Move streams/ to the Intelligent-Tiering storage class"
  type        = bool
  default     = true
}
