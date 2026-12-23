# One provider for the region; tags on every resource. With offline_plan = true (only ci.tfvars) the provider never
# calls AWS: no credential check, no account id lookup, no instance metadata. That is why no module may use a data
# source that reads from AWS (deploy/ci/terraform-datasources.py checks it).
provider "aws" {
  region = var.region

  skip_credentials_validation = var.offline_plan
  skip_requesting_account_id  = var.offline_plan
  skip_metadata_api_check     = var.offline_plan
  skip_region_validation      = var.offline_plan

  default_tags {
    tags = local.tags
  }
}

# CloudFront only takes certificates from us-east-1 (modules/cdn).
provider "aws" {
  alias  = "us_east_1"
  region = "us-east-1"

  skip_credentials_validation = var.offline_plan
  skip_requesting_account_id  = var.offline_plan
  skip_metadata_api_check     = var.offline_plan
  skip_region_validation      = var.offline_plan

  default_tags {
    tags = local.tags
  }
}

locals {
  tags = {
    Project     = "sparta"
    Environment = "aws"
    ManagedBy   = "terraform"
  }
}
