output "secret_arns" {
  description = "secret name => ARN (for the IAM policies, modules/iam)"
  value = merge(
    { for s in aws_secretsmanager_secret.db : s.name => s.arn },
    { for s in aws_secretsmanager_secret.redis : s.name => s.arn },
    { (aws_secretsmanager_secret.jwt.name) = aws_secretsmanager_secret.jwt.arn },
    { (aws_secretsmanager_secret.web_gateway.name) = aws_secretsmanager_secret.web_gateway.arn },
    { (aws_secretsmanager_secret.cloudfront_key.name) = aws_secretsmanager_secret.cloudfront_key.arn },
    { (aws_secretsmanager_secret.video_cursor_key.name) = aws_secretsmanager_secret.video_cursor_key.arn },
    { (aws_secretsmanager_secret.engagement_cursor_key.name) = aws_secretsmanager_secret.engagement_cursor_key.arn },
    { (aws_secretsmanager_secret.web_origin_header.name) = aws_secretsmanager_secret.web_origin_header.arn },
    { (aws_secretsmanager_secret.linkerd_trust_anchor.name) = aws_secretsmanager_secret.linkerd_trust_anchor.arn },
  )
}
