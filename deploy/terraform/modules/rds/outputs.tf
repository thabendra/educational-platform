output "endpoints" {
  description = "instance name => host:port"
  value       = { for k, db in aws_db_instance.this : k => db.endpoint }
}

output "databases" {
  description = "instance name => the service databases it holds"
  value       = var.instances
}

output "master_secret_arns" {
  description = "instance name => the RDS-managed master secret (for the external-secrets role, modules/iam)"
  value       = { for k, db in aws_db_instance.this : k => db.master_user_secret[0].secret_arn }
}
