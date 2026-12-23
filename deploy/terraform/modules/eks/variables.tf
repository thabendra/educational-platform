variable "name" {
  description = "Cluster name"
  type        = string
  default     = "sparta"
}

variable "kubernetes_version" {
  description = "EKS Kubernetes version (pinned; standard support only, extended support costs six times more)"
  type        = string
  default     = "1.37"
}

variable "partition" {
  description = "AWS partition (managed policy ARNs)"
  type        = string
}

variable "subnet_ids" {
  description = "The private subnets, one per zone: control-plane network interfaces and nodes"
  type        = list(string)
}

variable "nodes_security_group_id" {
  description = "The nodes security group (modules/network): ALB → pods, nodes → data stores"
  type        = string
}

variable "api_access_cidrs" {
  description = "Who may reach the public endpoint (IAM is still required for every call)"
  type        = list(string)
}

variable "data_key_arn" {
  description = "KMS key that encrypts Kubernetes Secrets in etcd"
  type        = string
}

variable "logs_key_arn" {
  description = "KMS key of the control-plane log group"
  type        = string
}

variable "log_retention_days" {
  description = "How long control-plane logs are kept"
  type        = number
  default     = 30
}

variable "node_groups" {
  description = "Managed node groups: general for the services; worker for video jobs (tainted, scaled from 0 by KEDA and the cluster autoscaler)"
  type = map(object({
    instance_type = string
    min           = number
    max           = number
    taint         = bool
  }))
  default = {
    general = { instance_type = "m6i.large", min = 2, max = 6, taint = false }
    worker  = { instance_type = "c6i.2xlarge", min = 0, max = 10, taint = true }
  }

  validation {
    condition     = alltrue([for g in values(var.node_groups) : contains(["m6i.large", "m6i.xlarge", "c6i.xlarge", "c6i.2xlarge"], g.instance_type)])
    error_message = "instance_type is one of m6i.large, m6i.xlarge, c6i.xlarge, c6i.2xlarge."
  }
}

variable "ci_deploy_role_arn" {
  description = "The CI deploy role (modules/github-oidc): edit rights in namespace sparta only"
  type        = string
}

variable "admin_principals" {
  description = "IAM roles (never users) with cluster admin rights, for example the SSO admin role"
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for p in var.admin_principals : can(regex("^arn:[a-z-]+:iam::[0-9]{12}:role/", p))])
    error_message = "admin_principals are IAM role ARNs."
  }
}
