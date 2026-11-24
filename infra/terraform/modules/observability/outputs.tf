output "dashboard_name" {
  description = "CloudWatch dashboard name."
  value       = aws_cloudwatch_dashboard.this.dashboard_name
}

output "alarm_topic_arn" {
  description = "SNS topic ARN of the alarms."
  value       = aws_sns_topic.alarms.arn
}

output "alarm_names" {
  description = "CloudWatch alarm names."
  value = concat(
    [aws_cloudwatch_metric_alarm.alb_5xx_rate.alarm_name, aws_cloudwatch_metric_alarm.dlq_depth.alarm_name],
    [for a in aws_cloudwatch_metric_alarm.running_below_desired : a.alarm_name],
  )
}

output "metric_namespace" {
  description = "Namespace of the log-derived metrics."
  value       = var.metric_namespace
}

output "budget_name" {
  description = "Budget name, or null when budgets_enabled is false."
  value       = try(aws_budgets_budget.monthly[0].name, null)
}
