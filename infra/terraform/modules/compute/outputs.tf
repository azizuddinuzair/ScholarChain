output "cluster_name" {
  description = "ECS cluster name."
  value       = aws_ecs_cluster.this.name
}

output "cluster_arn" {
  description = "ECS cluster ARN."
  value       = aws_ecs_cluster.this.arn
}

output "service_names" {
  description = "ECS service name per service."
  value       = { for k, s in aws_ecs_service.this : k => s.name }
}

output "task_definition_families" {
  description = "Task definition family per service (scripts/rollback.sh redeploys earlier revisions of these)."
  value       = { for k, t in aws_ecs_task_definition.this : k => t.family }
}

output "task_definition_arns" {
  description = "Task definition ARN (with revision) per service."
  value       = { for k, t in aws_ecs_task_definition.this : k => t.arn }
}

output "graph_loader" {
  description = "One-off graph-loader task: family, task definition ARN, container name, and log group."
  value = {
    task_definition_family = aws_ecs_task_definition.graph_loader.family
    task_definition_arn    = aws_ecs_task_definition.graph_loader.arn
    container_name         = "graph-loader"
    log_group_name         = aws_cloudwatch_log_group.graph_loader.name
    log_stream_prefix      = "ecs/graph-loader"
  }
}

output "log_group_names" {
  description = "Log group name per service."
  value       = { for k, g in aws_cloudwatch_log_group.service : k => g.name }
}
