output "endpoints" {
  description = "service => primary endpoint address"
  value       = { for k, group in aws_elasticache_replication_group.this : k => group.primary_endpoint_address }
}

output "auth_tokens" {
  description = "service => AUTH token (stored by modules/secrets as sparta/<service>/redis)"
  value       = { for k, p in random_password.auth : k => p.result }
  sensitive   = true
}
