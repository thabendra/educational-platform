# Everything an AWS lookup would otherwise tell us is a variable (offline plan rule). Sizes are added by the modules
# that use them, with the spec's defaults.

variable "region" {
  description = "AWS region"
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = can(regex("^[a-z]{2}-[a-z]+-[0-9]$", var.region))
    error_message = "region looks like eu-west-1."
  }
}

variable "partition" {
  description = "AWS partition (ARNs are built from it, never looked up)"
  type        = string
  default     = "aws"

  validation {
    condition     = contains(["aws", "aws-cn", "aws-us-gov"], var.partition)
    error_message = "partition is aws, aws-cn or aws-us-gov."
  }
}

variable "zones" {
  description = "The two availability zones everything that serves traffic is spread over (NFR-RE-01, A-21)"
  type        = list(string)
  default     = ["eu-west-1a", "eu-west-1b"]

  validation {
    condition     = length(var.zones) == 2 && length(distinct(var.zones)) == 2
    error_message = "zones needs exactly two different availability zones."
  }
}

variable "account_id" {
  description = "AWS account id (part of the bucket names; never looked up)"
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id is 12 digits."
  }
}

variable "domain" {
  description = "The domain: app.<domain>, api.<domain>, media.<domain>"
  type        = string

  validation {
    condition     = can(regex("^([a-z0-9-]+\\.)+[a-z]{2,}$", var.domain))
    error_message = "domain is a lower-case domain name such as sparta.example."
  }
}

variable "api_access_cidrs" {
  description = "Who may reach the EKS public endpoint (IAM is still required). GitHub-hosted runners have no fixed addresses."
  type        = list(string)
  default     = ["0.0.0.0/0"]

  validation {
    condition     = alltrue([for c in var.api_access_cidrs : can(cidrnetmask(c))])
    error_message = "api_access_cidrs holds IPv4 CIDRs."
  }
}

variable "admin_principals" {
  description = "IAM roles (never users) with cluster admin rights, for example the SSO admin role"
  type        = list(string)
  default     = []
}

variable "github_repository" {
  description = "owner/name of the repository whose production deploy jobs may assume sparta-ci-deploy"
  type        = string
  default     = "thabendra/educational-platform"
}

# tflint-ignore: terraform_unused_declarations # used by budget (sub-problem 5); remove this line then
variable "budget_email" {
  description = "Who gets the monthly budget alarm"
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[^@\\s]+@[^@\\s]+$", var.budget_email))
    error_message = "budget_email is an email address."
  }
}

variable "offline_plan" {
  description = "true only in CI: the provider calls nothing in AWS, so a plan works with fake credentials"
  type        = bool
  default     = false
}
