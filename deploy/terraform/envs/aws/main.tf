# envs/aws calls every module (PLT-10 layout). Still to come: storage and edge, compute and access.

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
