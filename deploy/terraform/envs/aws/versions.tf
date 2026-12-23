# The AWS environment (PLT-10). Never applied (CR-01): CI runs init without backend, validate, tflint, trivy config
# and an offline plan with fake credentials. The day it is used: envs/bootstrap first (the state bucket), then
#   terraform init -backend-config="bucket=sparta-tfstate-<account id>" -backend-config="region=<region>"
terraform {
  # 1.10 or newer: the S3 backend locks with a lock file next to the state (use_lockfile), no DynamoDB table.
  required_version = ">= 1.10.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0" # exact, as in envs/local; .terraform.lock.hcl pins the checksums
    }
    random = {
      source  = "hashicorp/random"
      version = "3.9.1" # passwords and AUTH tokens (stored in Secrets Manager)
    }
    tls = {
      source  = "hashicorp/tls"
      version = "4.4.2" # the CloudFront key pair of the stream cookies, the Linkerd trust anchor
    }
  }

  backend "s3" {
    key          = "envs/aws/terraform.tfstate"
    encrypt      = true
    use_lockfile = true
    # bucket and region come from -backend-config at init (they contain the account id)
  }
}
