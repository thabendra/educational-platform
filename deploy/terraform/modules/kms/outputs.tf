output "data_key_arn" {
  description = "The data key: RDS, Redis, S3, SQS, SNS, Secrets Manager"
  value       = aws_kms_key.data.arn
}

output "logs_key_arn" {
  description = "The logs key: CloudWatch Logs"
  value       = aws_kms_key.logs.arn
}
