variable "instances" {
  description = "RDS instances (A-22) and the service databases each holds (created by the db-bootstrap Job, PLT-11)"
  type        = map(list(string))
  default = {
    core   = ["account", "video"]
    social = ["engagement", "chat", "notification"]
  }
}

variable "instance_class" {
  description = "Instance class of both instances"
  type        = string
  default     = "db.t4g.medium"

  validation {
    condition     = contains(["db.t4g.medium", "db.t4g.large", "db.m7g.large", "db.m7g.xlarge"], var.instance_class)
    error_message = "instance_class is one of db.t4g.medium, db.t4g.large, db.m7g.large, db.m7g.xlarge."
  }
}

variable "storage_gb" {
  description = "Storage at creation; autoscaling grows it up to max_storage_gb"
  type        = number
  default     = 50
}

variable "max_storage_gb" {
  description = "Storage autoscaling limit"
  type        = number
  default     = 200
}

variable "backup_retention_days" {
  description = "Automated backups kept"
  type        = number
  default     = 30
}

variable "log_retention_days" {
  description = "How long the PostgreSQL logs (slow queries over 1 s) are kept in CloudWatch"
  type        = number
  default     = 30
}

variable "subnet_ids" {
  description = "The data subnets, one per zone"
  type        = list(string)
}

variable "security_group_id" {
  description = "The data security group (5432 only from the EKS nodes)"
  type        = string
}

variable "data_key_arn" {
  description = "KMS key for storage, the master password secret and Performance Insights"
  type        = string
}

variable "logs_key_arn" {
  description = "KMS key of the log groups"
  type        = string
}
