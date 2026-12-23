# envs/aws calls every module (PLT-10 layout). Still to come: compute and access.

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

  cloudfront_key_pair_id = module.cdn.stream_key_pair_id
  cloudfront_private_key = module.cdn.stream_private_key
  web_origin_header      = module.cdn.origin_verify_header
}

module "s3" {
  source       = "../../modules/s3"
  raw_bucket   = "sparta-raw-${var.account_id}" # bucket names are global on AWS
  media_bucket = "sparta-media-${var.account_id}"
  kms_key_arn  = module.kms.data_key_arn
  cors_origins = ["https://app.${var.domain}"]

  media_distribution_arn = module.cdn.media_distribution_arn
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

module "cdn" {
  source                       = "../../modules/cdn"
  domain                       = var.domain
  zone_id                      = module.edge.zone_id
  media_bucket_regional_domain = module.s3.media_bucket_regional_domain

  providers = {
    aws           = aws
    aws.us_east_1 = aws.us_east_1
  }
}
