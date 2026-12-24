variable "account_id" {
  description = "AWS account id (ARNs and the trust condition; never looked up)"
  type        = string
}

variable "region" {
  description = "AWS region (ARNs)"
  type        = string
}

variable "partition" {
  description = "AWS partition (ARNs)"
  type        = string
}

variable "cluster_name" {
  description = "EKS cluster the Pod Identity associations belong to"
  type        = string
}

variable "service_accounts" {
  description = "role => Kubernetes namespace and service account that gets it (Pod Identity). PLT-11 installs the tools under these names."
  type        = map(object({ namespace = string, service_account = string }))
  default = {
    account                      = { namespace = "sparta", service_account = "account" }
    video                        = { namespace = "sparta", service_account = "video" }
    worker                       = { namespace = "sparta", service_account = "worker" }
    engagement                   = { namespace = "sparta", service_account = "engagement" }
    chat                         = { namespace = "sparta", service_account = "chat" }
    notification                 = { namespace = "sparta", service_account = "notification" }
    gateway                      = { namespace = "sparta", service_account = "gateway" }
    graphql                      = { namespace = "sparta", service_account = "graphql" }
    web                          = { namespace = "sparta", service_account = "web" }
    external-secrets             = { namespace = "platform", service_account = "external-secrets" }
    aws-load-balancer-controller = { namespace = "platform", service_account = "aws-load-balancer-controller" }
    keda                         = { namespace = "platform", service_account = "keda-operator" }
    otel-collector               = { namespace = "platform", service_account = "otel-collector" }
    cluster-autoscaler           = { namespace = "platform", service_account = "cluster-autoscaler" }
    external-dns                 = { namespace = "platform", service_account = "external-dns" }
  }
}

variable "data_key_arn" {
  description = "The data KMS key (S3, Secrets Manager objects)"
  type        = string
}

variable "raw_bucket_arn" {
  type = string
}

variable "media_bucket_arn" {
  type = string
}

variable "media_distribution_arn" {
  description = "Video invalidates paths of the media distribution"
  type        = string
}

variable "ses_identity_arn" {
  description = "Account sends email from this identity only"
  type        = string
}

variable "ses_configuration_set_arn" {
  description = "The configuration set every email uses"
  type        = string
}

variable "rds_master_secret_arns" {
  description = "The RDS-managed master secrets (external-secrets syncs them for the db-bootstrap Job, PLT-11)"
  type        = list(string)
}

variable "zone_arn" {
  description = "The SPARTA hosted zone (external-dns)"
  type        = string
}

variable "messaging_statements" {
  description = "role => its statements for topics, queues and the data key: the messaging module's iam_statements (PLT-12). Statements, not JSON, so plan-summary.py can read them in the plan (AC-5)"
  type = map(list(object({
    sid       = string
    actions   = list(string)
    resources = list(string)
    condition = list(object({ test = string, variable = string, values = list(string) }))
  })))
  default = {}
}
