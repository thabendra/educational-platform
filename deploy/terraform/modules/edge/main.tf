# The public entry in the region (PLT-10 modules/edge): the Route 53 zone, the ALB certificate and the WAF ACL.
# The ALB itself is created by the AWS Load Balancer Controller from the Ingresses (PLT-11), which attaches this
# certificate and ACL. ExternalDNS (PLT-11) creates the records of api.<domain> and web-origin.<domain> (the web
# CloudFront origin) pointing at it: Terraform can't, the ALB doesn't exist yet (offline plan rule).

resource "aws_route53_zone" "this" {
  name    = var.domain
  comment = "SPARTA"
}

# api.<domain> (gateway) and web-origin.<domain> (the web distribution's origin): both served by the ALB.
resource "aws_acm_certificate" "alb" {
  domain_name               = "api.${var.domain}"
  subject_alternative_names = ["web-origin.${var.domain}"]
  validation_method         = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}

resource "aws_route53_record" "alb_validation" {
  for_each = {
    for o in aws_acm_certificate.alb.domain_validation_options : o.domain_name => {
      name   = o.resource_record_name
      type   = o.resource_record_type
      record = o.resource_record_value
    }
  }
  zone_id         = aws_route53_zone.this.zone_id
  name            = each.value.name
  type            = each.value.type
  records         = [each.value.record]
  ttl             = 300
  allow_overwrite = true
}

resource "aws_acm_certificate_validation" "alb" {
  certificate_arn         = aws_acm_certificate.alb.arn
  validation_record_fqdns = [for r in aws_route53_record.alb_validation : r.fqdn]
}

# ── WAF in front of the ALB: AWS managed rule groups plus a rate rule per IP.
locals {
  managed_rule_groups = ["AWSManagedRulesCommonRuleSet", "AWSManagedRulesKnownBadInputsRuleSet", "AWSManagedRulesAmazonIpReputationList"]
}

resource "aws_wafv2_web_acl" "alb" {
  name        = "sparta-alb"
  description = "SPARTA ALB: AWS managed rules and a rate limit per IP"
  scope       = "REGIONAL"

  default_action {
    allow {}
  }

  dynamic "rule" {
    for_each = local.managed_rule_groups
    content {
      name     = rule.value
      priority = rule.key + 1
      override_action {
        none {}
      }
      statement {
        managed_rule_group_statement {
          vendor_name = "AWS"
          name        = rule.value
        }
      }
      visibility_config {
        cloudwatch_metrics_enabled = true
        metric_name                = rule.value
        sampled_requests_enabled   = true
      }
    }
  }

  rule {
    name     = "rate-per-ip"
    priority = length(local.managed_rule_groups) + 1
    action {
      block {} # 403
    }
    statement {
      rate_based_statement {
        limit                 = var.rate_limit_per_5_minutes
        evaluation_window_sec = 300
        aggregate_key_type    = "IP"
      }
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "rate-per-ip"
      sampled_requests_enabled   = true
    }
  }

  visibility_config {
    cloudwatch_metrics_enabled = true
    metric_name                = "sparta-alb"
    sampled_requests_enabled   = true
  }
}
