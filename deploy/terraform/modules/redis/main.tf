# One ElastiCache Redis 7 per service (PLT-10, A-23): account, gateway and web with a replica in the other zone and
# automatic failover; video, chat and notification single node (accepted risk). TLS required, AUTH token,
# encrypted at rest with the data key. The tokens are stored in Secrets Manager by modules/secrets.

locals {
  policies = toset([for s in values(var.stores) : s.policy])
}

resource "aws_elasticache_subnet_group" "this" {
  name       = "sparta-data"
  subnet_ids = var.subnet_ids
}

resource "aws_elasticache_parameter_group" "this" {
  for_each = local.policies
  name     = "sparta-redis7-${each.key}"
  family   = "redis7"

  parameter {
    name  = "maxmemory-policy"
    value = each.key
  }
}

# 64 letters and digits: AUTH tokens may not contain @, " or /, and need 16 to 128 characters.
resource "random_password" "auth" {
  for_each = var.stores
  length   = 64
  special  = false
}

resource "aws_elasticache_replication_group" "this" {
  for_each = var.stores

  replication_group_id = "sparta-${each.key}"
  description          = "SPARTA ${each.key} Redis"
  engine               = "redis"
  engine_version       = "7.1"
  node_type            = var.node_type
  port                 = 6379
  parameter_group_name = aws_elasticache_parameter_group.this[each.value.policy].name

  num_cache_clusters         = each.value.failover ? 2 : 1
  automatic_failover_enabled = each.value.failover
  multi_az_enabled           = each.value.failover

  subnet_group_name  = aws_elasticache_subnet_group.this.name
  security_group_ids = [var.security_group_id]

  at_rest_encryption_enabled = true
  kms_key_id                 = var.data_key_arn
  transit_encryption_enabled = true # AUTH needs TLS: the token would otherwise cross the network in clear text
  transit_encryption_mode    = "required"
  auth_token                 = random_password.auth[each.key].result

  auto_minor_version_upgrade = true
  maintenance_window         = "sun:04:00-sun:05:00"
}
