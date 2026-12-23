# envs/aws calls every module (PLT-10 layout). Topics and queues come with PLT-12 (modules/messaging).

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

  cloudfront_reads       = true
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

module "eks" {
  source                  = "../../modules/eks"
  partition               = var.partition
  subnet_ids              = module.network.private_subnet_ids
  nodes_security_group_id = module.network.security_group_ids.nodes
  api_access_cidrs        = var.api_access_cidrs
  data_key_arn            = module.kms.data_key_arn
  logs_key_arn            = module.kms.logs_key_arn
  ci_deploy_role_arn      = module.github_oidc.deploy_role_arn
  admin_principals        = var.admin_principals
}

module "ecr" {
  source      = "../../modules/ecr"
  kms_key_arn = module.kms.data_key_arn
}

module "github_oidc" {
  source            = "../../modules/github-oidc"
  github_repository = var.github_repository
  cluster_arn       = module.eks.cluster_arn
  repository_arns   = values(module.ecr.repository_arns)
}

module "iam" {
  source                    = "../../modules/iam"
  account_id                = var.account_id
  region                    = var.region
  partition                 = var.partition
  cluster_name              = module.eks.cluster_name
  data_key_arn              = module.kms.data_key_arn
  raw_bucket_arn            = module.s3.raw_bucket_arn
  media_bucket_arn          = module.s3.media_bucket_arn
  media_distribution_arn    = module.cdn.media_distribution_arn
  ses_identity_arn          = module.ses.identity_arn
  ses_configuration_set_arn = module.ses.configuration_set_arn
  rds_master_secret_arns    = values(module.rds.master_secret_arns)
  zone_arn                  = module.edge.zone_arn
}

module "observability" {
  source       = "../../modules/observability"
  account_id   = var.account_id
  partition    = var.partition
  logs_key_arn = module.kms.logs_key_arn
}

module "budget" {
  source = "../../modules/budget"
  email  = var.budget_email
}
