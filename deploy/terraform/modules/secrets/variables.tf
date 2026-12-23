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

variable "cloudfront_key_pair_id" {
  description = "Id of the CloudFront public key the stream cookies are signed for (modules/cdn)"
  type        = string
}

variable "cloudfront_private_key" {
  description = "Private key Video signs the stream cookies with (modules/cdn): sparta/video/cloudfront-key"
  type        = string
  sensitive   = true
}

variable "web_origin_header" {
  description = "name and value of the header CloudFront adds to requests to the ALB (modules/cdn): sparta/web/origin-header"
  type        = object({ name = string, value = string })
  sensitive   = true
}
