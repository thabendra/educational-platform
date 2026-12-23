variable "name" {
  description = "Name prefix of every resource"
  type        = string
  default     = "sparta"
}

variable "cidr" {
  description = "VPC address range; per zone a public /24, a private /20 and a data /24 are cut from it"
  type        = string
  default     = "10.20.0.0/16"

  validation {
    condition     = can(cidrnetmask(var.cidr)) && endswith(var.cidr, "/16")
    error_message = "cidr is an IPv4 /16 (the subnet layout assumes it)."
  }
}

variable "zones" {
  description = "The two availability zones"
  type        = list(string)

  validation {
    condition     = length(var.zones) == 2 && length(distinct(var.zones)) == 2
    error_message = "zones needs exactly two different availability zones."
  }
}

variable "account_id" {
  description = "AWS account id (the flow-log role's trust condition)"
  type        = string
}

variable "region" {
  description = "AWS region (VPC endpoint service names)"
  type        = string
}

variable "partition" {
  description = "AWS partition"
  type        = string
}

variable "logs_key_arn" {
  description = "KMS key of the flow-log group (modules/kms logs key)"
  type        = string
}

variable "flow_log_retention_days" {
  description = "How long VPC flow logs are kept"
  type        = number
  default     = 30
}

variable "interface_endpoints" {
  description = "AWS services reached through interface endpoints (§9.1); S3 has a gateway endpoint"
  type        = list(string)
  default     = ["sqs", "sns", "email", "secretsmanager", "kms", "ecr.api", "ecr.dkr", "logs", "xray", "sts", "eks-auth"]
}
