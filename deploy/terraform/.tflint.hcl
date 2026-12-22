# tflint (PLT-10): the AWS ruleset finds what validate can't (invalid instance types, deprecated arguments, ...).
# Run by deploy/ci/terraform-check.sh for envs/aws and envs/bootstrap, including the modules they call.
config {
  call_module_type = "all"
}

plugin "terraform" {
  enabled = true
  preset  = "recommended"
}

plugin "aws" {
  enabled = true
  version = "0.50.0"
  source  = "github.com/terraform-linters/tflint-ruleset-aws"
}
