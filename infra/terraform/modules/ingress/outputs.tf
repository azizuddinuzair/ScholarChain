output "alb_arn" {
  description = "ALB ARN."
  value       = aws_lb.this.arn
}

output "alb_arn_suffix" {
  description = "ALB ARN suffix (CloudWatch LoadBalancer dimension)."
  value       = aws_lb.this.arn_suffix
}

output "alb_dns_name" {
  description = "ALB DNS name."
  value       = aws_lb.this.dns_name
}

output "https_listener_arn" {
  description = "HTTPS listener ARN."
  value       = aws_lb_listener.https.arn
}

output "target_group_arns" {
  description = "Target group ARN per API service."
  value       = { for k, tg in aws_lb_target_group.api : k => tg.arn }
}

output "target_group_arn_suffixes" {
  description = "Target group ARN suffix per API service (CloudWatch TargetGroup dimension)."
  value       = { for k, tg in aws_lb_target_group.api : k => tg.arn_suffix }
}

output "certificate_arn" {
  description = "ACM ARN of the imported self-signed certificate (no key material)."
  value       = aws_acm_certificate.alb.arn
}

output "listener_rule_arns" {
  description = "Listener rule ARNs (the ECS services wait for these, so their target groups are attached)."
  value       = [for r in aws_lb_listener_rule.route : r.arn]
}
