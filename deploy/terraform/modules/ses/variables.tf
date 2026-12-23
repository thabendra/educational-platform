variable "domain" {
  description = "The sending domain (no-reply@<domain>)"
  type        = string
}

variable "zone_id" {
  description = "Route 53 zone of the domain (modules/edge): DKIM, MAIL FROM and SPF records"
  type        = string
}

variable "region" {
  description = "AWS region (the MAIL FROM MX record points to SES in this region)"
  type        = string
}
