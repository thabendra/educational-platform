# One ECR repository per service (PLT-10 modules/ecr). Images are built and verified in GHCR (PLT-09); the day SPARTA
# is deployed, the deploy stage copies the verified image here, so nodes pull through the ECR VPC endpoints, never
# through the NAT gateways. Tags are immutable (a commit id is never reused), every push is scanned, the last 30 kept.

variable "services" {
  description = "Services with an image: repository sparta/<service>"
  type        = list(string)
  default     = ["account", "video", "worker", "engagement", "chat", "notification", "gateway", "graphql", "web"]
}

variable "kms_key_arn" {
  description = "KMS key for the images (the data key)"
  type        = string
}

variable "keep_images" {
  description = "Images kept per repository"
  type        = number
  default     = 30
}

resource "aws_ecr_repository" "this" {
  for_each             = toset(var.services)
  name                 = "sparta/${each.key}"
  image_tag_mutability = "IMMUTABLE"

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.kms_key_arn
  }
}

resource "aws_ecr_lifecycle_policy" "this" {
  for_each   = aws_ecr_repository.this
  repository = each.value.name
  policy = jsonencode({
    rules = [{
      rulePriority = 1
      description  = "Keep the last ${var.keep_images} images"
      selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = var.keep_images }
      action       = { type = "expire" }
    }]
  })
}

output "repository_arns" {
  description = "service => repository ARN (the CI deploy role pushes here)"
  value       = { for k, r in aws_ecr_repository.this : k => r.arn }
}
