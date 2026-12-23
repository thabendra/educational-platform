output "role_arns" {
  description = "role => ARN"
  value       = { for k, r in aws_iam_role.this : k => r.arn }
}
