# envs/aws calls every module (PLT-10 layout). Still to come: cdn, then compute and access.

module "kms" {
  source     = "../../modules/kms"
  account_id = var.account_id
  region     = var.region
  partition  = var.partition
}

module "network" {
  source       = "../../modules/network"
  zones        = var.zones
  account_id   = var.account_id
  region       = var.region
  partition    = var.partition
  logs_key_arn = module.kms.logs_key_arn
}

module "rds" {
  source            = "../../modules/rds"
  subnet_ids        = module.network.data_subnet_ids
  security_group_id = module.network.security_group_ids.data
  data_key_arn      = module.kms.data_key_arn
  logs_key_arn      = module.kms.logs_key_arn
}

module "redis" {
  source            = "../../modules/redis"
  subnet_ids        = module.network.data_subnet_ids
  security_group_id = module.network.security_group_ids.data
  data_key_arn      = module.kms.data_key_arn
}

module "secrets" {
  source            = "../../modules/secrets"
  database_services = flatten(values(module.rds.databases))
  redis_tokens      = module.redis.auth_tokens
  data_key_arn      = module.kms.data_key_arn
}

module "s3" {
  source       = "../../modules/s3"
  raw_bucket   = "sparta-raw-${var.account_id}" # bucket names are global on AWS
  media_bucket = "sparta-media-${var.account_id}"
  kms_key_arn  = module.kms.data_key_arn
  cors_origins = ["https://app.${var.domain}"]
}

module "edge" {
  source = "../../modules/edge"
  domain = var.domain
}

module "ses" {
  source  = "../../modules/ses"
  domain  = var.domain
  zone_id = module.edge.zone_id
  region  = var.region
}
