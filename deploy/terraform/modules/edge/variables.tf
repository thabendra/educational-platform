variable "domain" {
  description = "The SPARTA domain; Terraform creates its Route 53 zone (the registrar then points to its name servers)"
  type        = string
}

variable "rate_limit_per_5_minutes" {
  description = "WAF rate rule: requests per IP in 5 minutes before 403 (a coarse shield; the real limits are GW-03)"
  type        = number
  default     = 2000
}
