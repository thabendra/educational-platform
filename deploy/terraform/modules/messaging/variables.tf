variable "kms_key_arn" {
  description = "The data KMS key (PLT-10 kms module): every topic and queue is encrypted with it (NFR-SE-02)"
  type        = string
}

variable "region" {
  description = "The region the topics and queues are in; with account_id it makes their ARNs"
  type        = string
}

variable "account_id" {
  description = "The AWS account id (000000000000 on LocalStack). ARNs are built from it, the same rule as the services' (PLT-04, PLT-05), so they are known in an offline plan"
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id is the 12-digit AWS account id."
  }
}
