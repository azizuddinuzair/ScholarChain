output "execution_role_arns" {
  description = "ECS task execution role ARN per service."
  value       = { for k, r in aws_iam_role.execution : k => r.arn }
}

output "task_role_arns" {
  description = "ECS task role ARN per service."
  value       = { for k, r in aws_iam_role.task : k => r.arn }
}

output "service_secret_parameter_arns" {
  description = "Per service: secret key (anthropic_api_key, voyage_api_key, api_token) -> SSM parameter ARN, exactly the parameters its execution role may read. Names only; no values."
  value = { for s in local.services : s => {
    for k in local.service_secrets[s] : k => local.ssm_arn[k]
  } }
}

output "neptune_load_task_role_arn" {
  description = "Task role ARN of the one-off graph-loader (Neptune bulk-load) task."
  value       = aws_iam_role.neptune_load_task.arn
}

output "graph_loader_execution_role_arn" {
  description = "Execution role ARN of the one-off graph-loader task."
  value       = aws_iam_role.graph_loader_execution.arn
}

output "neptune_loader_role_arn" {
  description = "Neptune bulk-loader role ARN (SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN)."
  value       = aws_iam_role.neptune_loader.arn
}

output "emr_service_role_name" {
  description = "EMR service role name."
  value       = aws_iam_role.emr_service.name
}

output "emr_service_role_arn" {
  description = "EMR service role ARN."
  value       = aws_iam_role.emr_service.arn
}

output "emr_instance_profile_name" {
  description = "EMR EC2 instance profile name."
  value       = aws_iam_instance_profile.emr_ec2.name
}

output "emr_ec2_role_arn" {
  description = "EMR EC2 instance role ARN."
  value       = aws_iam_role.emr_ec2.arn
}
