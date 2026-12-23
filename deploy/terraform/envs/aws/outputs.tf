# What deploy/platform/install.sh aws reads (terraform output -raw) to set up the cluster's tools (PLT-11). Names
# and ids only, never a secret: the secrets reach the cluster through External Secrets.
output "region" {
  description = "AWS region (External Secrets, the Load Balancer Controller, KEDA's triggers)"
  value       = var.region
}

output "cluster_name" {
  description = "EKS cluster name (the Load Balancer Controller, cluster-autoscaler's auto-discovery)"
  value       = module.eks.cluster_name
}

output "vpc_id" {
  description = "VPC id (the Load Balancer Controller; it doesn't read it from the instance metadata)"
  value       = module.network.vpc_id
}

output "domain" {
  description = "The domain (ExternalDNS manages records under it only)"
  value       = var.domain
}

output "zone_id" {
  description = "Route 53 hosted zone id (ExternalDNS changes this zone only, as its role allows)"
  value       = module.edge.zone_id
}

output "alb_certificate_arn" {
  description = "ACM certificate of the ALB (the gateway's Ingress)"
  value       = module.edge.alb_certificate_arn
}

output "rds_master_secret_arns" {
  description = "RDS instance => ARN of its master user secret (the db-bootstrap Job)"
  value       = module.rds.master_secret_arns
}

output "db_instances" {
  description = "The db-bootstrap Job's instances, one word each: name|host:port|master secret ARN|databases (comma-separated); one string, so install.sh reads it with output -raw like the others"
  value = join(" ", [
    for name, databases in module.rds.databases :
    "${name}|${module.rds.endpoints[name]}|${module.rds.master_secret_arns[name]}|${join(",", databases)}"
  ])
}
