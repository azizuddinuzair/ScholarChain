# Course environment.
#   Step 1 (Phase 12a): foundation, network, data stores, base IAM, Neptune.
#   Step 2 (Phase 12b): ALB (ingress), ECS services and auto scaling (compute), dashboard, alarms
#   and budget (observability), EMR security configuration (emr).
#
# Resume 01: us-east-2 (R1), Fargate bounds for the 4 vCPU quota (R2), multi-node EMR default (R3),
# checkov fixes: VPC flow logs and ALB access logs to the logs bucket, Neptune audit log, AZ
# allowlist (R6).
#
# Repair 01: the one-off graph-loader task (R4: task definition, security group, execution role,
# log group; the load task role is limited to the Neptune loader actions), the Container Insights
# log group under Terraform (R3), and the cleanup_mode and stateful-safety outputs that
# scripts/cleanup.sh checks before it deletes anything (R2).
#
# Dependency order: data buckets and the logs bucket policy -> network (VPC flow logs need the
# policy) -> IAM (loader role) -> Neptune (created last of the data
# stores) -> runtime task role policies (which need the Neptune cluster resource ID) -> ALB ->
# ECS services (after the listener rules, so their target groups are attached) -> dashboard and
# alarms.

module "network" {
  source = "../../modules/network"

  name_prefix           = local.name_prefix
  vpc_cidr              = var.vpc_cidr
  allowed_ingress_cidrs = var.allowed_ingress_cidrs
  service_ports         = var.service_ports
  neptune_port          = var.neptune_port
  availability_zone_ids = var.availability_zone_ids
  flow_log_bucket_arn   = module.data.log_delivery.bucket_arn
  flow_log_prefix       = local.flow_log_prefix
}

module "data" {
  source = "../../modules/data"

  name_prefix                     = local.name_prefix
  account_id                      = local.account_id
  region                          = local.region
  partition                       = local.partition
  alb_log_prefix                  = local.alb_log_prefix
  flow_log_prefix                 = local.flow_log_prefix
  bucket_name_suffix              = var.bucket_name_suffix
  deletion_protection             = local.deletion_protection
  ecr_force_delete                = var.cleanup_mode
  emr_log_prefix                  = var.emr_log_prefix
  jobs_visibility_timeout_seconds = var.jobs_visibility_timeout_seconds
  jobs_max_receives               = var.jobs_max_receives
  jobs_receive_wait_seconds       = var.jobs_receive_wait_seconds
  service_names                   = local.service_names
  s3vectors_enabled               = var.vector_backend == "s3vectors"
}

module "iam" {
  source = "../../modules/iam"

  name_prefix                 = local.name_prefix
  account_id                  = local.account_id
  region                      = local.region
  partition                   = local.partition
  bucket_arns                 = module.data.bucket_arns
  dynamodb_table_arns         = module.data.dynamodb_table_arns
  jobs_queue_arn              = module.data.jobs_queue.arn
  jobs_dlq_arn                = module.data.jobs_dlq.arn
  ecr_repository_arns         = { for k, r in module.data.ecr_repositories : k => r.arn }
  log_group_names             = local.log_group_names
  ssm_parameter_names         = var.ssm_parameter_names
  neptune_cluster_resource_id = module.neptune.cluster_resource_id
  neptune_load_prefix         = var.neptune_load_prefix
  graph_loader_log_group_name = local.graph_loader_log_group_name
  emr_log_prefix              = var.emr_log_prefix
  llm_provider                = var.llm_provider
  bedrock_model_id            = var.bedrock_model_id
  vector_bucket_arn           = try(module.data.vector_bucket.arn, null)
}

module "neptune" {
  source = "../../modules/neptune"

  name_prefix                = local.name_prefix
  engine_version             = var.neptune_engine_version
  preferred_instance_classes = var.neptune_preferred_instance_classes
  port                       = var.neptune_port
  query_timeout_ms           = var.neptune_query_timeout_ms
  subnet_ids                 = module.network.private_subnet_ids
  security_group_id          = module.network.neptune_security_group_id
  loader_role_arn            = module.iam.neptune_loader_role_arn
  deletion_protection        = local.deletion_protection
  skip_final_snapshot        = local.neptune_skip_final_snapshot
  backup_retention_days      = var.neptune_backup_retention_days
  audit_log_retention_days   = var.log_retention_days
}

module "ingress" {
  source = "../../modules/ingress"

  name_prefix                  = local.name_prefix
  vpc_id                       = module.network.vpc_id
  subnet_ids                   = module.network.public_subnet_ids
  alb_security_group_id        = module.network.alb_security_group_id
  api_ports                    = local.api_ports
  deletion_protection          = local.deletion_protection
  access_logs_bucket           = module.data.log_delivery.bucket
  access_logs_prefix           = local.alb_log_prefix
  idle_timeout_seconds         = var.alb_idle_timeout_seconds
  ssl_policy                   = var.alb_ssl_policy
  certificate_validity_hours   = var.self_signed_cert_validity_hours
  health_check                 = var.target_health_check
  deregistration_delay_seconds = var.deregistration_delay_seconds
  service_selector_header      = var.service_selector_header
}

module "compute" {
  source = "../../modules/compute"

  name_prefix                       = local.name_prefix
  region                            = local.region
  service_names                     = local.service_names
  fargate_services                  = var.fargate_services
  image_uris                        = local.image_uris
  execution_role_arns               = module.iam.execution_role_arns
  task_role_arns                    = module.iam.task_role_arns
  subnet_ids                        = module.network.public_subnet_ids
  security_group_ids                = module.network.service_security_group_ids
  container_ports                   = local.container_ports
  target_group_arns                 = module.ingress.target_group_arns
  environment                       = local.service_env
  secrets                           = local.service_secrets
  commands                          = local.service_commands
  log_group_names                   = local.log_group_names
  log_retention_days                = var.log_retention_days
  readonly_root_filesystem          = var.readonly_root_filesystem
  health_check_grace_period_seconds = var.health_check_grace_period_seconds
  cpu_target_percent                = var.cpu_target_percent
  request_count_targets             = var.request_count_targets
  scale_out_cooldown_seconds        = var.scale_out_cooldown_seconds
  scale_in_cooldown_seconds         = var.scale_in_cooldown_seconds
  alb_arn_suffix                    = module.ingress.alb_arn_suffix
  target_group_arn_suffixes         = module.ingress.target_group_arn_suffixes

  # Phase 14 timeout prep: the module adds these to every service's environment.
  runtime_tuning = {
    graph_timeout_ms         = var.retrieval_graph_timeout_ms
    neptune_query_timeout_ms = var.neptune_client_query_timeout_ms
    synchronous_deadline_ms  = var.api_synchronous_deadline_ms
    api_max_threads          = var.api_max_threads
  }

  # Repair 01 ruling R4: one-off graph-loader task (no service; scripts/load-graph.sh runs it).
  graph_loader = {
    image              = var.graph_loader_image
    cpu                = var.graph_loader_cpu
    memory             = var.graph_loader_memory
    execution_role_arn = module.iam.graph_loader_execution_role_arn
    task_role_arn      = module.iam.neptune_load_task_role_arn
    log_group_name     = local.graph_loader_log_group_name
  }

  # ECS refuses a service whose target group is not yet attached to a listener.
  depends_on = [module.ingress]
}

module "observability" {
  source = "../../modules/observability"

  name_prefix                 = local.name_prefix
  region                      = local.region
  metric_namespace            = "ScholarChain/${var.environment}"
  cluster_name                = module.compute.cluster_name
  service_names               = local.service_names
  log_group_names             = module.compute.log_group_names
  workflow_services           = local.workflow_services
  alb_arn_suffix              = module.ingress.alb_arn_suffix
  target_group_arn_suffixes   = module.ingress.target_group_arn_suffixes
  jobs_queue_name             = module.data.jobs_queue.name
  jobs_dlq_name               = module.data.jobs_dlq.name
  dynamodb_table_names        = module.data.dynamodb_table_names
  neptune_cluster_identifier  = module.neptune.cluster_identifier
  alarm_5xx_rate_percent      = var.alarm_5xx_rate_percent
  alarm_5xx_min_requests      = var.alarm_5xx_min_requests
  alert_email_addresses       = var.alert_email_addresses
  budgets_enabled             = var.budgets_enabled
  budget_limit_usd            = var.budget_limit_usd
  budget_alert_thresholds_usd = var.budget_alert_thresholds_usd
}

module "emr" {
  source = "../../modules/emr"

  name_prefix    = local.name_prefix
  require_imdsv2 = var.emr_require_imdsv2
}
