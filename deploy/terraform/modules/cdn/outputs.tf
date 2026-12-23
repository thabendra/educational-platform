output "web_distribution_arn" {
  value = aws_cloudfront_distribution.web.arn
}

output "media_distribution_arn" {
  description = "The only reader of the media bucket (modules/s3) and the target of Video's invalidations (modules/iam)"
  value       = aws_cloudfront_distribution.media.arn
}

output "stream_key_pair_id" {
  description = "Id of the public key Video signs the stream cookies for"
  value       = aws_cloudfront_public_key.streams.id
}

output "stream_private_key" {
  description = "Stored as sparta/video/cloudfront-key (modules/secrets)"
  value       = tls_private_key.streams.private_key_pem
  sensitive   = true
}

output "origin_verify_header" {
  description = "name and value of the header CloudFront adds to every request to the ALB (sparta/web/origin-header)"
  value       = { name = local.origin_verify_header, value = random_password.origin_verify.result }
  sensitive   = true
}
