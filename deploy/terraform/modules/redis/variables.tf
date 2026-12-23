variable "stores" {
  description = "One Redis per service that has one (A-23, CR-27): failover = primary + replica in the other zone"
  type = map(object({
    failover = bool
    policy   = string
  }))
  default = {
    account      = { failover = true, policy = "noeviction" }
    gateway      = { failover = true, policy = "volatile-ttl" }
    web          = { failover = true, policy = "noeviction" } # sessions and refresh tokens (W03-11): never evicted
    video        = { failover = false, policy = "noeviction" }
    chat         = { failover = false, policy = "noeviction" }
    notification = { failover = false, policy = "noeviction" }
  }

  validation {
    condition     = alltrue([for s in values(var.stores) : contains(["noeviction", "volatile-ttl"], s.policy)])
    error_message = "policy is noeviction or volatile-ttl (§6.1)."
  }
}

variable "node_type" {
  description = "Node type of every Redis"
  type        = string
  default     = "cache.t4g.small"

  validation {
    condition     = contains(["cache.t4g.small", "cache.t4g.medium", "cache.m7g.large"], var.node_type)
    error_message = "node_type is one of cache.t4g.small, cache.t4g.medium, cache.m7g.large."
  }
}

variable "subnet_ids" {
  description = "The data subnets, one per zone"
  type        = list(string)
}

variable "security_group_id" {
  description = "The data security group (6379 only from the EKS nodes)"
  type        = string
}

variable "data_key_arn" {
  description = "KMS key for encryption at rest"
  type        = string
}
