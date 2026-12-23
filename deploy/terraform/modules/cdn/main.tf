# The two CloudFront distributions (PLT-10 modules/cdn, CR-27):
#   web    app.<domain> → the ALB (origin web-origin.<domain>, created by ExternalDNS, PLT-11) → web server pods.
#          Only /_next/static/* is cached (1 year); everything else goes to the web server with its cookies and query
#          string, and its headers (CSP, HSTS, ... W00-08) come back unchanged: no response-headers policy (AC-11).
#          A secret header proves to the ALB that a request came through CloudFront. The bare <domain> redirects.
#   media  media.<domain> → sparta-media through OAC. /streams/* need the signed cookie (trusted key group);
#          thumbnails don't. CORS allows https://app.<domain> with credentials (the player sends the cookies, A-35).
# Certificates for CloudFront must be in us-east-1: the aws.us_east_1 provider.

locals {
  app    = "app.${var.domain}"
  media  = "media.${var.domain}"
  origin = "web-origin.${var.domain}"
  # AWS managed policies (fixed ids, the same in every account)
  caching_disabled             = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" # Managed-CachingDisabled
  all_viewer_except_host       = "b689b0a8-53d0-40ab-baf2-68738e2966ac" # Managed-AllViewerExceptHostHeader
  origin_verify_header         = "X-Origin-Verify"
  one_year                     = 31536000
  distribution_aliases         = { web = [local.app, var.domain], media = [local.media] }
  distribution_record_families = toset(["A", "AAAA"])
}

# ── Certificate (us-east-1): app.<domain>, <domain>, media.<domain>
resource "aws_acm_certificate" "cdn" {
  provider                  = aws.us_east_1
  domain_name               = local.app
  subject_alternative_names = [var.domain, local.media]
  validation_method         = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}

resource "aws_route53_record" "cdn_validation" {
  for_each = {
    for o in aws_acm_certificate.cdn.domain_validation_options : o.domain_name => {
      name   = o.resource_record_name
      type   = o.resource_record_type
      record = o.resource_record_value
    }
  }
  zone_id         = var.zone_id
  name            = each.value.name
  type            = each.value.type
  records         = [each.value.record]
  ttl             = 300
  allow_overwrite = true
}

resource "aws_acm_certificate_validation" "cdn" {
  provider                = aws.us_east_1
  certificate_arn         = aws_acm_certificate.cdn.arn
  validation_record_fqdns = [for r in aws_route53_record.cdn_validation : r.fqdn]
}

# ── Shared cache policy: 1 year, nothing in the cache key but the path (immutable files: /_next/static, streams,
#    versioned thumbnails).
resource "aws_cloudfront_cache_policy" "immutable" {
  name        = "sparta-immutable-1y"
  comment     = "Immutable files: 1 year, path only"
  min_ttl     = 0
  default_ttl = local.one_year
  max_ttl     = local.one_year

  parameters_in_cache_key_and_forwarded_to_origin {
    enable_accept_encoding_brotli = true
    enable_accept_encoding_gzip   = true
    cookies_config {
      cookie_behavior = "none"
    }
    headers_config {
      header_behavior = "none"
    }
    query_strings_config {
      query_string_behavior = "none"
    }
  }
}

# ── web
resource "random_password" "origin_verify" {
  length  = 48
  special = false
}

# The bare <domain> answers with a redirect to app.<domain>; everything else passes.
resource "aws_cloudfront_function" "apex_redirect" {
  name    = "sparta-apex-redirect"
  runtime = "cloudfront-js-2.0"
  comment = "Redirect ${var.domain} to ${local.app}"
  publish = true
  code    = <<-EOT
    function handler(event) {
      var request = event.request;
      if (request.headers.host && request.headers.host.value === '${var.domain}') {
        var qs = Object.keys(request.querystring).map(function (k) {
          var v = request.querystring[k];
          return v.value === '' ? k : k + '=' + v.value;
        }).join('&');
        return {
          statusCode: 301,
          statusDescription: 'Moved Permanently',
          headers: { location: { value: 'https://${local.app}' + request.uri + (qs ? '?' + qs : '') } }
        };
      }
      return request;
    }
  EOT
}

# Accepted (trivy): no WAF here; the WAF sits on the ALB this distribution forwards to (modules/edge, one ACL).
#trivy:ignore:AWS-0011:exp:2027-06-30
resource "aws_cloudfront_distribution" "web" {
  enabled         = true
  comment         = "SPARTA web app (CR-27)"
  aliases         = local.distribution_aliases.web
  price_class     = var.price_class
  http_version    = "http2and3"
  is_ipv6_enabled = true

  origin {
    origin_id   = "alb"
    domain_name = local.origin
    custom_origin_config {
      http_port              = 80
      https_port             = 443
      origin_protocol_policy = "https-only"
      origin_ssl_protocols   = ["TLSv1.2"]
    }
    custom_header {
      name  = local.origin_verify_header
      value = random_password.origin_verify.result
    }
  }

  # Pages: never cached; cookies, query string and headers (but Host: the ALB serves web-origin.<domain>) forwarded.
  default_cache_behavior {
    target_origin_id         = "alb"
    viewer_protocol_policy   = "redirect-to-https"
    allowed_methods          = ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"]
    cached_methods           = ["GET", "HEAD"]
    cache_policy_id          = local.caching_disabled
    origin_request_policy_id = local.all_viewer_except_host
    compress                 = true

    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.apex_redirect.arn
    }
  }

  # Next.js build files: content-hashed names, cached for 1 year.
  ordered_cache_behavior {
    path_pattern           = "/_next/static/*"
    target_origin_id       = "alb"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    cache_policy_id        = aws_cloudfront_cache_policy.immutable.id
    compress               = true
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    acm_certificate_arn      = aws_acm_certificate_validation.cdn.certificate_arn
    ssl_support_method       = "sni-only"
    minimum_protocol_version = "TLSv1.2_2021"
  }
}

# ── media
resource "aws_cloudfront_origin_access_control" "media" {
  name                              = "sparta-media"
  description                       = "CloudFront reads sparta-media; the bucket allows nobody else"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

# Signed cookies for /streams/*: CloudFront knows the public key; Video signs with the private key, which only
# Secrets Manager holds (sparta/video/cloudfront-key, modules/secrets).
resource "tls_private_key" "streams" {
  algorithm = "RSA"
  rsa_bits  = 2048
}

resource "aws_cloudfront_public_key" "streams" {
  name        = "sparta-streams"
  comment     = "Signs the stream cookies (Video)"
  encoded_key = tls_private_key.streams.public_key_pem
}

resource "aws_cloudfront_key_group" "streams" {
  name    = "sparta-streams"
  comment = "Who may sign /streams/* cookies"
  items   = [aws_cloudfront_public_key.streams.id]
}

resource "aws_cloudfront_response_headers_policy" "media_cors" {
  name    = "sparta-media-cors"
  comment = "CORS for https://${local.app} with credentials (the player sends the stream cookies)"

  cors_config {
    access_control_allow_credentials = true
    access_control_allow_origins {
      items = ["https://${local.app}"]
    }
    access_control_allow_methods {
      items = ["GET", "HEAD", "OPTIONS"]
    }
    access_control_allow_headers {
      items = ["Range"]
    }
    access_control_expose_headers {
      items = ["Content-Length", "Content-Range", "ETag"]
    }
    access_control_max_age_sec = 3600
    origin_override            = true
  }
}

# Accepted (trivy): no WAF; it serves only stream files behind signed cookies and public thumbnails, nothing to
# post to; a CloudFront WAF ACL is another monthly cost.
#trivy:ignore:AWS-0011:exp:2027-06-30
resource "aws_cloudfront_distribution" "media" {
  enabled         = true
  comment         = "SPARTA media: streams and thumbnails"
  aliases         = local.distribution_aliases.media
  price_class     = var.price_class
  http_version    = "http2and3"
  is_ipv6_enabled = true

  origin {
    origin_id                = "media"
    domain_name              = var.media_bucket_regional_domain
    origin_access_control_id = aws_cloudfront_origin_access_control.media.id
  }

  # Thumbnails: public.
  default_cache_behavior {
    target_origin_id           = "media"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD", "OPTIONS"]
    cached_methods             = ["GET", "HEAD"]
    cache_policy_id            = aws_cloudfront_cache_policy.immutable.id
    response_headers_policy_id = aws_cloudfront_response_headers_policy.media_cors.id
    compress                   = true
  }

  # Streams: only with a valid signed cookie.
  ordered_cache_behavior {
    path_pattern               = "/streams/*"
    target_origin_id           = "media"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD", "OPTIONS"]
    cached_methods             = ["GET", "HEAD"]
    cache_policy_id            = aws_cloudfront_cache_policy.immutable.id
    response_headers_policy_id = aws_cloudfront_response_headers_policy.media_cors.id
    trusted_key_groups         = [aws_cloudfront_key_group.streams.id]
    compress                   = true
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    acm_certificate_arn      = aws_acm_certificate_validation.cdn.certificate_arn
    ssl_support_method       = "sni-only"
    minimum_protocol_version = "TLSv1.2_2021"
  }
}

# ── DNS: app.<domain>, <domain> → web; media.<domain> → media (IPv4 and IPv6 aliases).
locals {
  distribution_records = merge([
    for d, names in local.distribution_aliases : {
      for pair in setproduct(names, local.distribution_record_families) : "${pair[0]} ${pair[1]}" => {
        distribution = d, name = pair[0], type = pair[1]
      }
    }
  ]...)
  distributions = { web = aws_cloudfront_distribution.web, media = aws_cloudfront_distribution.media }
}

resource "aws_route53_record" "distribution" {
  for_each = local.distribution_records
  zone_id  = var.zone_id
  name     = each.value.name
  type     = each.value.type

  alias {
    name                   = local.distributions[each.value.distribution].domain_name
    zone_id                = local.distributions[each.value.distribution].hosted_zone_id
    evaluate_target_health = false
  }
}
