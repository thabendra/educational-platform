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

variable "data_key_service_grants" {
  description = "[{service, source_arns}]: AWS services that may use the data key, each only for the listed resources (the messaging module's key_grants, PLT-12)"
  type = list(object({
    service     = string
    source_arns = list(string)
  }))
  default = []
}
