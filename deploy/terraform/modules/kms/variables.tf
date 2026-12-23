variable "account_id" {
  description = "AWS account id (key policies; never looked up)"
  type        = string
}

variable "region" {
  description = "AWS region (the CloudWatch Logs service principal and log group ARNs)"
  type        = string
}

variable "partition" {
  description = "AWS partition, aws outside China and GovCloud"
  type        = string
}
