# Security groups (§8.14): internet → alb → nodes → data. One resource per rule, each with a description, so a plan
# shows exactly which port opens. Security groups are stateful: replies need no rule of their own.

resource "aws_security_group" "alb" {
  name        = "${var.name}-alb"
  description = "SPARTA load balancers: HTTPS from the internet"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-alb" }
}

resource "aws_security_group" "nodes" {
  name        = "${var.name}-nodes"
  description = "SPARTA EKS nodes"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-nodes" }
}

resource "aws_security_group" "data" {
  name        = "${var.name}-data"
  description = "SPARTA RDS and Redis: only from the EKS nodes"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-data" }
}

resource "aws_security_group" "endpoints" {
  name        = "${var.name}-endpoints"
  description = "SPARTA VPC interface endpoints: HTTPS from inside the VPC"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-endpoints" }
}

# ── alb: the public entry. HTTPS only (no port 80: CloudFront and clients use HTTPS).
resource "aws_vpc_security_group_ingress_rule" "alb_https" {
  security_group_id = aws_security_group.alb.id
  description       = "HTTPS from the internet (api.<domain>, and CloudFront for app.<domain>)"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_nodes" {
  security_group_id            = aws_security_group.alb.id
  description                  = "To the pods on the nodes (ALB targets are pod addresses, any port)"
  ip_protocol                  = "tcp"
  from_port                    = 0
  to_port                      = 65535
  referenced_security_group_id = aws_security_group.nodes.id
}

# ── nodes
resource "aws_vpc_security_group_ingress_rule" "nodes_from_alb" {
  security_group_id            = aws_security_group.nodes.id
  description                  = "From the load balancers to the pods"
  ip_protocol                  = "tcp"
  from_port                    = 0
  to_port                      = 65535
  referenced_security_group_id = aws_security_group.alb.id
}

resource "aws_vpc_security_group_ingress_rule" "nodes_from_nodes" {
  security_group_id            = aws_security_group.nodes.id
  description                  = "Between nodes and pods (Kubernetes networking; NetworkPolicies narrow it, PLT-11)"
  ip_protocol                  = "-1"
  referenced_security_group_id = aws_security_group.nodes.id
}

# Accepted (trivy): the nodes pull images from ghcr.io and call services outside AWS through the NAT gateways;
# their addresses are not fixed. Only this rule: every other security group keeps its narrow rules.
#trivy:ignore:AWS-0104:exp:2027-06-30
resource "aws_vpc_security_group_egress_rule" "nodes_out" {
  security_group_id = aws_security_group.nodes.id
  description       = "Out through the NAT gateways (container images from ghcr.io) and to the VPC"
  ip_protocol       = "-1"
  cidr_ipv4         = "0.0.0.0/0"
}

# ── data: PostgreSQL and Redis, only from the nodes. No egress rule: the data stores start no connections.
resource "aws_vpc_security_group_ingress_rule" "data_postgres" {
  security_group_id            = aws_security_group.data.id
  description                  = "PostgreSQL from the EKS nodes"
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  referenced_security_group_id = aws_security_group.nodes.id
}

resource "aws_vpc_security_group_ingress_rule" "data_redis" {
  security_group_id            = aws_security_group.data.id
  description                  = "Redis from the EKS nodes"
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379
  referenced_security_group_id = aws_security_group.nodes.id
}

# ── endpoints
resource "aws_vpc_security_group_ingress_rule" "endpoints_https" {
  security_group_id = aws_security_group.endpoints.id
  description       = "HTTPS to the AWS service endpoints from inside the VPC"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = var.cidr
}
