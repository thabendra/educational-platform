# envs/aws calls every module (PLT-10 layout). Still to come: the data stores, storage and edge, compute and access.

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
