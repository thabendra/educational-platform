variable "domain" {
  description = "The SPARTA domain: app.<domain> (and the bare <domain>, redirected) and media.<domain>"
  type        = string
}

variable "zone_id" {
  description = "Route 53 zone of the domain (modules/edge)"
  type        = string
}

variable "media_bucket_regional_domain" {
  description = "Origin of the media distribution (modules/s3)"
  type        = string
}

variable "price_class" {
  description = "CloudFront edge locations used: PriceClass_100 is Europe and North America"
  type        = string
  default     = "PriceClass_100"

  validation {
    condition     = contains(["PriceClass_100", "PriceClass_200", "PriceClass_All"], var.price_class)
    error_message = "price_class is PriceClass_100, PriceClass_200 or PriceClass_All."
  }
}
