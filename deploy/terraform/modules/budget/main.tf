# The cost alarm (PLT-10 modules/budget): an email when the month's actual cost passes 80 % of USD 50, and when the
# forecast passes 100 %.

variable "limit_usd" {
  description = "Monthly budget in USD"
  type        = number
  default     = 50
}

variable "email" {
  description = "Who gets the alarm"
  type        = string
  sensitive   = true
}

resource "aws_budgets_budget" "monthly" {
  name         = "sparta-monthly"
  budget_type  = "COST"
  limit_amount = tostring(var.limit_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 80
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.email]
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.email]
  }
}
