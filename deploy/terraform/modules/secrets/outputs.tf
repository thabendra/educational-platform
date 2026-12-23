output "secret_arns" {
  description = "secret name => ARN (for the IAM policies, modules/iam)"
  value = merge(
    { for s in aws_secretsmanager_secret.db : s.name => s.arn },
    { for s in aws_secretsmanager_secret.redis : s.name => s.arn },
    { (aws_secretsmanager_secret.jwt.name) = aws_secretsmanager_secret.jwt.arn },
    { (aws_secretsmanager_secret.web_gateway.name) = aws_secretsmanager_secret.web_gateway.arn },
  )
}
