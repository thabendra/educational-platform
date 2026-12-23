output "identity_arn" {
  description = "For the account role (ses:SendEmail from this identity only, modules/iam)"
  value       = aws_sesv2_email_identity.domain.arn
}

output "configuration_set" {
  value = aws_sesv2_configuration_set.this.configuration_set_name
}
