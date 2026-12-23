output "vpc_id" {
  value = aws_vpc.this.id
}

output "vpc_cidr" {
  value = aws_vpc.this.cidr_block
}

output "public_subnet_ids" {
  description = "In zone order"
  value       = [for z in var.zones : aws_subnet.public[z].id]
}

output "private_subnet_ids" {
  description = "In zone order (EKS nodes)"
  value       = [for z in var.zones : aws_subnet.private[z].id]
}

output "data_subnet_ids" {
  description = "In zone order (RDS, Redis subnet groups)"
  value       = [for z in var.zones : aws_subnet.data[z].id]
}

output "security_group_ids" {
  description = "alb, nodes, data, endpoints"
  value = {
    alb       = aws_security_group.alb.id
    nodes     = aws_security_group.nodes.id
    data      = aws_security_group.data.id
    endpoints = aws_security_group.endpoints.id
  }
}
