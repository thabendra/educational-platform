output "zone_id" {
  value = aws_route53_zone.this.zone_id
}

output "zone_arn" {
  description = "For the external-dns role (modules/iam)"
  value       = aws_route53_zone.this.arn
}

output "name_servers" {
  description = "Set these at the domain's registrar (a manual step, README)"
  value       = aws_route53_zone.this.name_servers
}

output "alb_certificate_arn" {
  description = "api.<domain> and web-origin.<domain>, for the Ingress annotations (PLT-11, W00-08)"
  value       = aws_acm_certificate_validation.alb.certificate_arn
}

output "waf_acl_arn" {
  description = "For the gateway and web Ingress annotations (PLT-11, W00-08)"
  value       = aws_wafv2_web_acl.alb.arn
}
