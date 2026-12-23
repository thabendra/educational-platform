variable "database_services" {
  description = "Services with their own database: sparta/<service>/db with the app and migrator users"
  type        = list(string)
}

variable "redis_tokens" {
  description = "service => Redis AUTH token (modules/redis): sparta/<service>/redis"
  type        = map(string)
  sensitive   = true
}

variable "data_key_arn" {
  description = "KMS key of every secret"
  type        = string
}

variable "recovery_window_days" {
  description = "How long a deleted secret can still be restored"
  type        = number
  default     = 30
}
