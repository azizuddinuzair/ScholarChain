# Outputs of the course environment (steps 1 and 2). No secrets: SSM parameters appear by name
# only, the ALB certificate by ARN only (its private key is never output).

output "region" {
  description = "AWS Region (AWS_REGION in the services; the Region the scripts use)."
  value       = local.region
}

output "name_prefix" {
  description = "Name prefix of the environment's resources (<project>-<environment>)."
  value       = local.name_prefix
}

output "default_tags" {
  description = "Default tags (course, project, environment, owner, cost center, expiration date). scripts/run-bounded-pipeline.sh puts them on the transient EMR cluster, which Terraform does not create; scripts/cleanup.sh filters its inventory by Project and Environment."
  value       = local.default_tags
}

output "availability_zones" {
  description = "Availability Zone names of the subnets."
  value       = module.network.availability_zones
}

output "logs_bucket_prefixes" {
  description = "Key prefixes in the logs bucket: EMR logs, ALB access logs, VPC flow logs."
  value = {
    emr       = var.emr_log_prefix
    alb       = "${local.alb_log_prefix}/"
    flow_logs = "${local.flow_log_prefix}/"
  }
}

output "fargate_bounds" {
  description = "Fargate task bounds per service and the vCPU totals checked against fargate_vcpu_quota."
  value = {
    services             = var.fargate_services
    quota_vcpu           = var.fargate_vcpu_quota
    max_vcpu             = sum([for s in values(var.fargate_services) : s.max_tasks * s.cpu]) / 1024
    max_vcpu_during_roll = (sum([for s in values(var.fargate_services) : s.max_tasks * s.cpu]) + max([for s in values(var.fargate_services) : s.max_tasks * s.cpu]...)) / 1024
  }
}

output "vpc_id" {
  description = "VPC ID."
  value       = module.network.vpc_id
}

output "public_subnet_ids" {
  description = "Public subnet IDs (ALB, ECS tasks, transient EMR node)."
  value       = module.network.public_subnet_ids
}

output "private_subnet_ids" {
  description = "Private subnet IDs (Neptune)."
  value       = module.network.private_subnet_ids
}

output "security_group_ids" {
  description = "Security group IDs."
  value = {
    alb         = module.network.alb_security_group_id
    services    = module.network.service_security_group_ids
    neptune     = module.network.neptune_security_group_id
    emr_primary = module.network.emr_primary_security_group_id
    emr_core    = module.network.emr_core_security_group_id
  }
}

output "bucket_names" {
  description = "S3 bucket names (data serves SCHOLARCHAIN_RAW_BUCKET, _CURATED_BUCKET and _GRAPH_BUCKET; rag serves SCHOLARCHAIN_RAG_BUCKET)."
  value       = module.data.bucket_names
}

output "dynamodb_table_names" {
  description = "DynamoDB table names by table key."
  value       = module.data.dynamodb_table_names
}

output "jobs_queue_name" {
  description = "Jobs queue name (SCHOLARCHAIN_JOBS_QUEUE_NAME)."
  value       = module.data.jobs_queue.name
}

output "jobs_queue_url" {
  description = "Jobs queue URL."
  value       = module.data.jobs_queue.url
}

output "jobs_dead_letter_queue_name" {
  description = "Jobs dead-letter queue name (SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME)."
  value       = module.data.jobs_dlq.name
}

output "jobs_dead_letter_queue_url" {
  description = "Jobs dead-letter queue URL."
  value       = module.data.jobs_dlq.url
}

output "ecr_repository_urls" {
  description = "ECR repository URL per service."
  value       = { for k, r in module.data.ecr_repositories : k => r.url }
}

output "neptune_endpoint" {
  description = "Neptune writer endpoint host (SCHOLARCHAIN_NEPTUNE_ENDPOINT)."
  value       = module.neptune.endpoint
}

output "neptune_reader_endpoint" {
  description = "Neptune reader endpoint host."
  value       = module.neptune.reader_endpoint
}

output "neptune_port" {
  description = "Neptune port (SCHOLARCHAIN_NEPTUNE_PORT)."
  value       = module.neptune.port
}

output "neptune_instance_class" {
  description = "Neptune instance class chosen from the preference list."
  value       = module.neptune.instance_class
}

output "neptune_loader_role_arn" {
  description = "Neptune bulk-loader role ARN (SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN)."
  value       = module.iam.neptune_loader_role_arn
}

output "neptune_load_prefix" {
  description = "Key prefix of the Neptune bulk-load files in the data bucket."
  value       = var.neptune_load_prefix
}

output "ecs_execution_role_arns" {
  description = "ECS task execution role ARN per service."
  value       = module.iam.execution_role_arns
}

output "ecs_task_role_arns" {
  description = "ECS task role ARN per service."
  value       = module.iam.task_role_arns
}

output "neptune_load_task_role_arn" {
  description = "Task role ARN of the one-off Neptune bulk-load task."
  value       = module.iam.neptune_load_task_role_arn
}

output "graph_loader" {
  description = "Inputs for scripts/load-graph.sh (repair 01 ruling R4): the one-off graph-loader task definition, its container, log group, network placement (public subnets with a public IP to pull the public ECR image; the security group may reach Neptune), and the task's vCPU."
  value = merge(module.compute.graph_loader, {
    cpu               = var.graph_loader_cpu
    subnet_ids        = module.network.public_subnet_ids
    security_group_id = module.network.graph_loader_security_group_id
    platform_version  = "1.4.0"
  })
}

output "neptune_cluster_identifier" {
  description = "Neptune cluster identifier (scripts/cleanup.sh checks its deletion protection with a read-only describe call)."
  value       = module.neptune.cluster_identifier
}

output "cleanup_mode" {
  description = "The applied cleanup_mode. scripts/cleanup.sh refuses to delete anything unless it is true (repair 01 ruling R2)."
  value       = var.cleanup_mode
}

output "stateful_safety" {
  description = "Applied deletion settings of the stateful resources (scripts/cleanup.sh checks them before it empties any bucket; repair 01 ruling R2)."
  value = {
    deletion_protection         = local.deletion_protection
    neptune_skip_final_snapshot = local.neptune_skip_final_snapshot
    ecr_force_delete            = var.cleanup_mode
  }
}

output "emr" {
  description = "Inputs for scripts/run-bounded-pipeline.sh (transient clusters with auto-termination, one at a time: a Hadoop cluster on hadoop_release_label, then a Spark cluster on spark_release_label; amendment 8). The shape follows emr_mode and is the same for both: multi-node = 1 primary + core_instance_count core instances; single-node = one primary_instance_type node and no core group. All instances on-demand."
  value = {
    hadoop_release_label   = var.hadoop_release_label
    spark_release_label    = var.spark_release_label
    mode                   = var.emr_mode
    primary_instance_type  = local.emr_shape.primary_instance_type
    core_instance_type     = local.emr_shape.core_instance_type
    core_instance_count    = local.emr_shape.core_instance_count
    total_vcpus            = local.emr_shape.total_vcpus
    ec2_vcpu_quota         = var.ec2_vcpu_quota
    market                 = "ON_DEMAND"
    idle_timeout_seconds   = var.emr_idle_timeout_seconds
    service_role           = module.iam.emr_service_role_name
    service_role_arn       = module.iam.emr_service_role_arn
    instance_profile       = module.iam.emr_instance_profile_name
    ec2_role_arn           = module.iam.emr_ec2_role_arn
    security_configuration = module.emr.security_configuration_name
    subnet_id              = module.network.public_subnet_ids[0]
    primary_security_group = module.network.emr_primary_security_group_id
    core_security_group    = module.network.emr_core_security_group_id
    log_uri                = "s3://${module.data.bucket_names["logs"]}/${var.emr_log_prefix}"
    data_bucket            = module.data.bucket_names["data"]
    prefixes = {
      raw          = "raw/"
      artifacts    = "artifacts/"
      er_decisions = "er-decisions/"
      hadoop       = "hadoop/"
      graph        = "graph/"
      neptune_load = var.neptune_load_prefix
    }
  }
}

output "alb_dns_name" {
  description = "ALB DNS name. Clients use https://<this> with curl -k (self-signed certificate)."
  value       = module.ingress.alb_dns_name
}

output "alb_https_url" {
  description = "HTTPS base URL of the API (self-signed certificate)."
  value       = "https://${module.ingress.alb_dns_name}"
}

output "alb_service_selector_header" {
  description = "Header that routes /healthz, /readyz and /metrics to evidence-graph-api (value evidence-graph-api)."
  value       = var.service_selector_header
}

output "alb_certificate_arn" {
  description = "ACM ARN of the self-signed certificate (no key material)."
  value       = module.ingress.certificate_arn
}

output "ecs_cluster_name" {
  description = "ECS cluster name."
  value       = module.compute.cluster_name
}

output "ecs_service_names" {
  description = "ECS service name per service."
  value       = module.compute.service_names
}

output "ecs_task_definition_families" {
  description = "Task definition family per service."
  value       = module.compute.task_definition_families
}

output "ecs_task_definition_arns" {
  description = "Task definition ARN (with revision) per service."
  value       = module.compute.task_definition_arns
}

output "image_uris" {
  description = "Image URI per service (repository URL and Git SHA tag)."
  value       = local.image_uris
}

output "log_group_names" {
  description = "CloudWatch log group per service."
  value       = module.compute.log_group_names
}

output "dashboard_name" {
  description = "CloudWatch dashboard name."
  value       = module.observability.dashboard_name
}

output "alarm_topic_arn" {
  description = "SNS topic of the alarms."
  value       = module.observability.alarm_topic_arn
}

output "alarm_names" {
  description = "CloudWatch alarm names."
  value       = module.observability.alarm_names
}

output "log_metric_namespace" {
  description = "Namespace of the log-derived metrics."
  value       = module.observability.metric_namespace
}

output "budget_name" {
  description = "Budget name, or null when budgets_enabled is false."
  value       = module.observability.budget_name
}

output "vector_bucket_name" {
  description = "S3 Vectors bucket name, or null when vector_backend = inprocess (nothing is created)."
  value       = try(module.data.vector_bucket.name, null)
}

output "ssm_parameter_names" {
  description = "Names (not values) of the SecureString parameters the human creates in the window."
  value       = var.ssm_parameter_names
}

output "service_switch_environment" {
  description = "Switch environment variables the task definitions set (names from config/scholarchain.conf)."
  value       = local.service_switch_env
}
