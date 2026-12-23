output "cluster_name" {
  value = aws_eks_cluster.this.name
}

output "cluster_arn" {
  description = "For the CI deploy role (eks:DescribeCluster) and the cluster-autoscaler role"
  value       = aws_eks_cluster.this.arn
}

output "node_group_names" {
  value = [for g in aws_eks_node_group.this : g.node_group_name]
}
