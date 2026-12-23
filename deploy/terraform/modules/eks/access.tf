# Who may use the Kubernetes API (access entries, authentication mode API): the CI deploy role edits namespace
# sparta only; the admin roles administer the cluster. IAM users are never allowed (variable validation).

locals {
  policy = "arn:${var.partition}:eks::aws:cluster-access-policy"
}

resource "aws_eks_access_entry" "ci_deploy" {
  cluster_name  = aws_eks_cluster.this.name
  principal_arn = var.ci_deploy_role_arn
}

resource "aws_eks_access_policy_association" "ci_deploy" {
  cluster_name  = aws_eks_cluster.this.name
  principal_arn = aws_eks_access_entry.ci_deploy.principal_arn
  policy_arn    = "${local.policy}/AmazonEKSEditPolicy"
  access_scope {
    type       = "namespace"
    namespaces = ["sparta"]
  }
}

resource "aws_eks_access_entry" "admin" {
  for_each      = toset(var.admin_principals)
  cluster_name  = aws_eks_cluster.this.name
  principal_arn = each.key
}

resource "aws_eks_access_policy_association" "admin" {
  for_each      = aws_eks_access_entry.admin
  cluster_name  = aws_eks_cluster.this.name
  principal_arn = each.value.principal_arn
  policy_arn    = "${local.policy}/AmazonEKSClusterAdminPolicy"
  access_scope {
    type = "cluster"
  }
}
