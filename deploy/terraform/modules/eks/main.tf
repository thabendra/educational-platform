# The EKS cluster (PLT-10 modules/eks): control plane in the private subnets of both zones, a private endpoint plus a
# public one limited to var.api_access_cidrs (IAM still decides every call: access entries only, no aws-auth map).
# Kubernetes Secrets are encrypted with the data key; every control-plane log goes to CloudWatch (logs key).

data "aws_iam_policy_document" "cluster_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "cluster" {
  name               = "${var.name}-eks-cluster"
  assume_role_policy = data.aws_iam_policy_document.cluster_assume.json
}

resource "aws_iam_role_policy_attachment" "cluster" {
  role       = aws_iam_role.cluster.name
  policy_arn = "arn:${var.partition}:iam::aws:policy/AmazonEKSClusterPolicy"
}

# Created before the cluster: otherwise EKS creates it, unencrypted and kept forever.
resource "aws_cloudwatch_log_group" "cluster" {
  name              = "/aws/eks/${var.name}/cluster"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.logs_key_arn
}

resource "aws_eks_cluster" "this" {
  name     = var.name
  version  = var.kubernetes_version
  role_arn = aws_iam_role.cluster.arn

  vpc_config {
    subnet_ids              = var.subnet_ids
    endpoint_private_access = true
    # Accepted (trivy): a public endpoint, because GitHub-hosted runners of the deploy stage have no fixed addresses.
    # Open to every address by default (var.api_access_cidrs); narrow it before a real apply (README).
    #trivy:ignore:AWS-0040:exp:2027-06-30
    endpoint_public_access = true
    #trivy:ignore:AWS-0041:exp:2027-06-30
    public_access_cidrs = var.api_access_cidrs
  }

  access_config {
    authentication_mode                         = "API"
    bootstrap_cluster_creator_admin_permissions = false # admins are named in access entries, not "whoever applied"
  }

  encryption_config {
    resources = ["secrets"]
    provider {
      key_arn = var.data_key_arn
    }
  }

  enabled_cluster_log_types = ["api", "audit", "authenticator", "controllerManager", "scheduler"]

  upgrade_policy {
    support_type = "STANDARD" # never slide into paid extended support: the cluster must be upgraded in time
  }

  depends_on = [aws_iam_role_policy_attachment.cluster, aws_cloudwatch_log_group.cluster]
}

# ── Add-ons. vpc-cni enforces NetworkPolicies (PLT-11); the Pod Identity agent hands each pod its own role.
# These three run on every node, so they come before the node groups (nodes join with the right network settings).
locals {
  node_addons = {
    vpc-cni                = jsonencode({ enableNetworkPolicy = "true" })
    kube-proxy             = null
    eks-pod-identity-agent = null
  }
}

resource "aws_eks_addon" "node" {
  for_each                    = local.node_addons
  cluster_name                = aws_eks_cluster.this.name
  addon_name                  = each.key
  configuration_values        = each.value
  resolve_conflicts_on_create = "OVERWRITE"
  resolve_conflicts_on_update = "OVERWRITE"
}

# coredns is a Deployment: it needs nodes to run on.
resource "aws_eks_addon" "coredns" {
  cluster_name                = aws_eks_cluster.this.name
  addon_name                  = "coredns"
  resolve_conflicts_on_create = "OVERWRITE"
  resolve_conflicts_on_update = "OVERWRITE"

  depends_on = [aws_eks_node_group.this]
}
