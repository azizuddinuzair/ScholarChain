variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "region" {
  description = "AWS Region of the dashboard widgets."
  type        = string
}

variable "metric_namespace" {
  description = "CloudWatch namespace of the log-derived metrics."
  type        = string
}

variable "cluster_name" {
  description = "ECS cluster name."
  type        = string
}

variable "service_names" {
  description = "ECS service names (equal to the application service names)."
  type        = list(string)
}

variable "log_group_names" {
  description = "Log group name per service."
  type        = map(string)
}

variable "workflow_services" {
  description = "Services that run the query workflow and log the \"workflow\" event (query-api, job-worker)."
  type        = list(string)
}

variable "alb_arn_suffix" {
  description = "ALB ARN suffix."
  type        = string
}

variable "target_group_arn_suffixes" {
  description = "Target group ARN suffix per API service."
  type        = map(string)
}

variable "jobs_queue_name" {
  description = "Jobs queue name."
  type        = string
}

variable "jobs_dlq_name" {
  description = "Jobs dead-letter queue name."
  type        = string
}

variable "dynamodb_table_names" {
  description = "DynamoDB table name per table key."
  type        = map(string)
}

variable "neptune_cluster_identifier" {
  description = "Neptune cluster identifier."
  type        = string
}

variable "alarm_5xx_rate_percent" {
  description = "ALB 5xx rate alarm threshold, percent of requests."
  type        = number
}

variable "alarm_5xx_min_requests" {
  description = "Minimum requests per minute before the 5xx rate is evaluated (avoids alarming on one failed request)."
  type        = number
}

variable "alert_email_addresses" {
  description = "E-mail addresses subscribed to the alarm topic and the budget notifications (may be empty)."
  type        = list(string)
}

variable "budgets_enabled" {
  description = "Create the AWS Budgets budget and its notifications."
  type        = bool
}

variable "budget_limit_usd" {
  description = "Monthly budget limit, USD."
  type        = number
}

variable "budget_alert_thresholds_usd" {
  description = "Actual-spend notification thresholds, USD."
  type        = list(number)
}
