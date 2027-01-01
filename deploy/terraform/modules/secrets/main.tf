# The SPARTA secrets in Secrets Manager (PLT-10, §8.14), all with the data key. External Secrets (PLT-11) syncs
# sparta/<service>/db and /redis into the Kubernetes Secrets <service>-db and <service>-redis, with the same keys as
# PLT-02 locally, so the charts don't change between environments. The generated values are in the Terraform state,
# which is why the state bucket is encrypted and readable only by the admin role (envs/bootstrap).

locals {
  db_users = { for pair in setproduct(var.database_services, ["app", "migrator"]) : "${pair[0]}-${pair[1]}" => pair }
}

resource "random_password" "db" {
  for_each = local.db_users
  length   = 32
  special  = false # used in SQL and connection strings by the db-bootstrap Job; 32 letters and digits is enough
}

resource "aws_secretsmanager_secret" "db" {
  for_each                = toset(var.database_services)
  name                    = "sparta/${each.key}/db"
  description             = "${each.key} database users (app, migrator)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "db" {
  for_each  = toset(var.database_services)
  secret_id = aws_secretsmanager_secret.db[each.key].id
  secret_string = jsonencode({
    "app-username"      = "${each.key}_app"
    "app-password"      = random_password.db["${each.key}-app"].result
    "migrator-username" = "${each.key}_migrator"
    "migrator-password" = random_password.db["${each.key}-migrator"].result
  })
}

resource "aws_secretsmanager_secret" "redis" {
  for_each                = nonsensitive(toset(keys(var.redis_tokens))) # the service names are not secret
  name                    = "sparta/${each.key}/redis"
  description             = "${each.key} Redis AUTH token"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "redis" {
  for_each      = aws_secretsmanager_secret.redis
  secret_id     = each.value.id
  secret_string = jsonencode({ password = var.redis_tokens[each.key] })
}

# A container only: Account's signing key set (ACC-01), written by scripts/ops/rotate-jwt-key.sh aws, never by
# Terraform. External Secrets copies it into the Secret account-jwt-keys, mounted into Account's pods.
resource "aws_secretsmanager_secret" "jwt" {
  name                    = "sparta/account/jwt-keys"
  description             = "account JWT signing key set (ACC-01, rotate-jwt-key.sh)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

# The key the web server sends to the gateway in X-Sparta-Web-Key (CR-27, GW-01).
resource "random_password" "web_gateway" {
  length  = 64
  special = false
}

resource "aws_secretsmanager_secret" "web_gateway" {
  name                    = "sparta/shared/web-gateway-key"
  description             = "shared key between the web server and the gateway (CR-27)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "web_gateway" {
  secret_id     = aws_secretsmanager_secret.web_gateway.id
  secret_string = jsonencode({ key = random_password.web_gateway.result })
}

# Video signs the /streams/* cookies with this key (A-35); CloudFront only knows its public half (modules/cdn).
resource "aws_secretsmanager_secret" "cloudfront_key" {
  name                    = "sparta/video/cloudfront-key"
  description             = "video: private key and key pair id for the CloudFront stream cookies"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "cloudfront_key" {
  secret_id     = aws_secretsmanager_secret.cloudfront_key.id
  secret_string = jsonencode({ "key-pair-id" = var.cloudfront_key_pair_id, "private-key" = var.cloudfront_private_key })
}

# Video's cursor key (CON-04, VID-11): signs the History list's cursors. The secret's whole value is the key (32 random
# bytes in base64), mounted as the file sparta.cursor.current-key. The rotation (a previous key) comes later.
resource "random_bytes" "video_cursor_key" {
  length = 32
}

resource "aws_secretsmanager_secret" "video_cursor_key" {
  name                    = "sparta/video/cursor-key"
  description             = "video: the HMAC key of its list cursors (CON-04)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "video_cursor_key" {
  secret_id     = aws_secretsmanager_secret.video_cursor_key.id
  secret_string = random_bytes.video_cursor_key.base64
}

# Engagement's cursor key (CON-04, ENG-05): its own, so one service's key never reads another's cursors. The same form
# as Video's: 32 random bytes in base64, mounted as the file sparta.cursor.current-key.
resource "random_bytes" "engagement_cursor_key" {
  length = 32
}

resource "aws_secretsmanager_secret" "engagement_cursor_key" {
  name                    = "sparta/engagement/cursor-key"
  description             = "engagement: the HMAC key of its list cursors (CON-04)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "engagement_cursor_key" {
  secret_id     = aws_secretsmanager_secret.engagement_cursor_key.id
  secret_string = random_bytes.engagement_cursor_key.base64
}

# The header that proves a request to the ALB came through the web distribution (CR-27); the web Ingress checks it
# (W00-08).
resource "aws_secretsmanager_secret" "web_origin_header" {
  name                    = "sparta/web/origin-header"
  description             = "web: the CloudFront origin header name and value"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "web_origin_header" {
  secret_id     = aws_secretsmanager_secret.web_origin_header.id
  secret_string = jsonencode(var.web_origin_header)
}

# The Linkerd trust anchor (PLT-11, A-17): the root every mesh identity chains to. External Secrets copies it into
# linkerd/linkerd-trust-anchor; cert-manager issues Linkerd's identity issuer from it (1 year, renewed). 10 years and
# never renewed by Terraform: a new anchor is a planned rotation (deploy/platform README), not a plan side effect.
resource "tls_private_key" "linkerd_trust_anchor" {
  algorithm   = "ECDSA"
  ecdsa_curve = "P256"
}

resource "tls_self_signed_cert" "linkerd_trust_anchor" {
  private_key_pem       = tls_private_key.linkerd_trust_anchor.private_key_pem
  is_ca_certificate     = true
  validity_period_hours = 87600
  allowed_uses          = ["cert_signing", "crl_signing"]
  subject {
    common_name = "root.linkerd.cluster.local"
  }
  lifecycle {
    ignore_changes = [validity_period_hours, allowed_uses, subject]
  }
}

resource "aws_secretsmanager_secret" "linkerd_trust_anchor" {
  name                    = "sparta/platform/linkerd-trust-anchor"
  description             = "Linkerd trust anchor: certificate and private key (PLT-11)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "linkerd_trust_anchor" {
  secret_id = aws_secretsmanager_secret.linkerd_trust_anchor.id
  secret_string = jsonencode({
    "tls.crt" = tls_self_signed_cert.linkerd_trust_anchor.cert_pem
    "tls.key" = tls_private_key.linkerd_trust_anchor.private_key_pem
  })
}
