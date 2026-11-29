# Compute: one ECS cluster (Fargate only, Container Insights on), one log group, task definition,
# and service per application service, and target-tracking auto scaling within the fixed bounds.
#
# - Images: <repository URL>:<Git SHA> set by scripts/package.sh (immutable tags in ECR).
# - Environment: the switches and resource names (no secret values). Secrets: SSM SecureString
#   parameters referenced by ARN in the "secrets" block; ECS resolves them at task start with the
#   execution role, so no value enters Terraform state or plan output.
# - Heap: sized from the task memory through JAVA_TOOL_OPTIONS (-XX:MaxRAMPercentage), never a
#   hardcoded -Xmx (the environment sets the value).
# - Logs: awslogs driver, one log group per service, retention from a variable, default
#   CloudWatch Logs encryption (AWS-managed).
# - Deployment: rolling (100 % minimum healthy, 200 % maximum) with the deployment circuit breaker
#   and automatic rollback. desired_count starts at min_tasks and is then owned by auto scaling.
#   200 % is the smallest maximum that lets a one-task service roll (ECS rounds the maximum down).
#   The environment validates that all services at maximum plus a second copy of the largest one
#   fit the Fargate vCPU quota (2.5 + 1.0 = 3.5 <= 4 vCPU), so a rolling deploy of any one service
#   stays within the quota (resume 01 ruling R2).
# - Scaling: CPU target tracking for every service, plus ALB request count per target for the two
#   API services. evidence-graph-api is the elasticity subject (its routes never call the LLM).

# Container Insights writes its performance events to this log group. ECS would create it on its
# own, outside Terraform, and it would survive terraform destroy; creating it here (before the
# cluster) gives it a retention and lets scripts/cleanup.sh remove it with the environment
# (repair 01 ruling R3: no AWS resource survives cleanup).
resource "aws_cloudwatch_log_group" "container_insights" {
  name              = "/aws/ecs/containerinsights/${var.name_prefix}/performance"
  retention_in_days = var.log_retention_days

  tags = { Name = "${var.name_prefix}-container-insights" }
}

resource "aws_ecs_cluster" "this" {
  name = var.name_prefix

  depends_on = [aws_cloudwatch_log_group.container_insights]

  # A literal, not a variable: the running and desired task counts on the dashboard and the
  # running-below-desired alarms need it, and "enhanced" costs more per metric.
  setting {
    name  = "containerInsights"
    value = "enabled"
  }

  tags = { Name = var.name_prefix }
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
    base              = 0
  }
}

resource "aws_cloudwatch_log_group" "service" {
  for_each = var.log_group_names

  name              = each.value
  retention_in_days = var.log_retention_days

  tags = { Name = each.value, Service = each.key }
}

locals {
  has_lb = { for s in var.service_names : s => contains(keys(var.target_group_arns), s) }

  # Phase 14 timeout prep: config overrides added to every service (see var.runtime_tuning).
  runtime_tuning_env = {
    SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS = tostring(var.runtime_tuning.graph_timeout_ms)
    SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS   = tostring(var.runtime_tuning.neptune_query_timeout_ms)
    SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS    = tostring(var.runtime_tuning.synchronous_deadline_ms)
    SCHOLARCHAIN_API_MAX_THREADS            = tostring(var.runtime_tuning.api_max_threads)
  }
  service_environment = { for s in var.service_names : s => merge(var.environment[s], local.runtime_tuning_env) }

  container_definitions = {
    for s in var.service_names : s => merge(
      {
        name                   = s
        image                  = var.image_uris[s]
        essential              = true
        readonlyRootFilesystem = var.readonly_root_filesystem
        stopTimeout            = 30

        # job-worker listens on its port for /healthz and /readyz only; it gets no port mapping
        # (no ingress, no target group).
        portMappings = local.has_lb[s] ? [{
          name          = "http"
          containerPort = var.container_ports[s]
          protocol      = "tcp"
        }] : []

        environment = [for k in sort(keys(local.service_environment[s])) : { name = k, value = local.service_environment[s][k] }]
        secrets     = [for k in sort(keys(var.secrets[s])) : { name = k, valueFrom = var.secrets[s][k] }]

        mountPoints = [{
          sourceVolume  = "tmp"
          containerPath = "/tmp"
          readOnly      = false
        }]

        linuxParameters = {
          initProcessEnabled = true
        }

        ulimits = [{
          name      = "nofile"
          softLimit = 65536
          hardLimit = 65536
        }]

        logConfiguration = {
          logDriver = "awslogs"
          options = {
            awslogs-group         = aws_cloudwatch_log_group.service[s].name
            awslogs-region        = var.region
            awslogs-stream-prefix = "ecs"
            mode                  = "non-blocking"
            max-buffer-size       = "4m"
          }
        }
      },
      # Only a non-empty command is sent; an empty one keeps the image default.
      { for k, v in { command = var.commands[s] } : k => v if length(v) > 0 },
    )
  }
}

resource "aws_ecs_task_definition" "this" {
  for_each = toset(var.service_names)

  family                   = "${var.name_prefix}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = tostring(var.fargate_services[each.key].cpu)
  memory                   = tostring(var.fargate_services[each.key].memory)
  execution_role_arn       = var.execution_role_arns[each.key]
  task_role_arn            = var.task_role_arns[each.key]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # Writable scratch space (Fargate task storage, encrypted by AWS with an AWS-owned key) for /tmp:
  # JVM temporary files and SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT (per-process ledgers).
  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([local.container_definitions[each.key]])

  # Phase 13: keep superseded revisions ACTIVE when Terraform replaces a task definition, so
  # scripts/rollback.sh can redeploy the previous recorded revision (an INACTIVE revision cannot
  # start new tasks). Revisions cost nothing; scripts/cleanup.sh deregisters the leftovers after
  # the environment is destroyed.
  skip_destroy = true

  tags = { Name = "${var.name_prefix}-${each.key}", Service = each.key }
}

resource "aws_ecs_service" "this" {
  for_each = toset(var.service_names)

  name            = each.key
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.this[each.key].arn
  desired_count   = var.fargate_services[each.key].min_tasks
  launch_type     = "FARGATE"
  # 1.4.0 is the current Fargate Linux platform version (LATEST resolves to it; pinned for
  # reproducibility).
  platform_version = "1.4.0"

  propagate_tags          = "SERVICE"
  enable_ecs_managed_tags = true
  enable_execute_command  = false

  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  health_check_grace_period_seconds = local.has_lb[each.key] ? var.health_check_grace_period_seconds : null

  network_configuration {
    subnets          = var.subnet_ids
    security_groups  = [var.security_group_ids[each.key]]
    assign_public_ip = true
  }

  dynamic "load_balancer" {
    for_each = local.has_lb[each.key] ? [1] : []
    content {
      target_group_arn = var.target_group_arns[each.key]
      container_name   = each.key
      container_port   = var.container_ports[each.key]
    }
  }

  wait_for_steady_state = false

  tags = { Name = "${var.name_prefix}-${each.key}", Service = each.key }

  lifecycle {
    # Auto scaling owns the running count after creation.
    ignore_changes = [desired_count]
  }
}

# ------------------------------------------------------------------------------------------------
# One-off graph-loader task (repair 01 ruling R4). No ECS service: scripts/load-graph.sh starts one
# task with `aws ecs run-task`, passing the loader commands (aws neptunedata start-loader-job and
# get-loader-job-status) as the command override; the task stops when they finish. Image: the
# public AWS CLI v2 image from public ECR, pinned by tag. 0.25 vCPU, so the Fargate total stays
# within the quota while it runs (the environment validates it).
# ------------------------------------------------------------------------------------------------

resource "aws_cloudwatch_log_group" "graph_loader" {
  name              = var.graph_loader.log_group_name
  retention_in_days = var.log_retention_days

  tags = { Name = var.graph_loader.log_group_name, Service = "graph-loader" }
}

resource "aws_ecs_task_definition" "graph_loader" {
  family                   = "${var.name_prefix}-graph-loader"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = tostring(var.graph_loader.cpu)
  memory                   = tostring(var.graph_loader.memory)
  execution_role_arn       = var.graph_loader.execution_role_arn
  task_role_arn            = var.graph_loader.task_role_arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # HOME points at this writable volume, so the CLI never writes to the read-only root.
  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([{
    name                   = "graph-loader"
    image                  = var.graph_loader.image
    essential              = true
    readonlyRootFilesystem = true
    stopTimeout            = 30

    # The command override of scripts/load-graph.sh is one shell script (sh -c). The default
    # command only prints the CLI version.
    entryPoint = ["/bin/sh", "-c"]
    command    = ["aws --version"]

    environment = [
      { name = "AWS_REGION", value = var.region },
      { name = "AWS_DEFAULT_REGION", value = var.region },
      { name = "AWS_PAGER", value = "" },
      { name = "HOME", value = "/tmp" },
    ]

    mountPoints = [{
      sourceVolume  = "tmp"
      containerPath = "/tmp"
      readOnly      = false
    }]

    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.graph_loader.name
        awslogs-region        = var.region
        awslogs-stream-prefix = "ecs"
      }
    }
  }])

  tags = { Name = "${var.name_prefix}-graph-loader", Service = "graph-loader" }
}

# ------------------------------------------------------------------------------------------------
# Auto scaling (bounded by min_tasks and max_tasks; the environment validates them against the
# Fargate vCPU quota, fargate_vcpu_quota)
# ------------------------------------------------------------------------------------------------

resource "aws_appautoscaling_target" "service" {
  for_each = aws_ecs_service.this

  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${each.value.name}"
  min_capacity       = var.fargate_services[each.key].min_tasks
  max_capacity       = var.fargate_services[each.key].max_tasks

  tags = { Name = "${var.name_prefix}-${each.key}-scaling", Service = each.key }
}

resource "aws_appautoscaling_policy" "cpu" {
  for_each = aws_appautoscaling_target.service

  name               = "${var.name_prefix}-${each.key}-cpu"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = each.value.service_namespace
  scalable_dimension = each.value.scalable_dimension
  resource_id        = each.value.resource_id

  target_tracking_scaling_policy_configuration {
    target_value       = var.cpu_target_percent
    scale_out_cooldown = var.scale_out_cooldown_seconds
    scale_in_cooldown  = var.scale_in_cooldown_seconds
    disable_scale_in   = false

    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
  }
}

resource "aws_appautoscaling_policy" "requests" {
  for_each = var.request_count_targets

  name               = "${var.name_prefix}-${each.key}-requests"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.service[each.key].service_namespace
  scalable_dimension = aws_appautoscaling_target.service[each.key].scalable_dimension
  resource_id        = aws_appautoscaling_target.service[each.key].resource_id

  target_tracking_scaling_policy_configuration {
    target_value       = each.value
    scale_out_cooldown = var.scale_out_cooldown_seconds
    scale_in_cooldown  = var.scale_in_cooldown_seconds
    disable_scale_in   = false

    predefined_metric_specification {
      predefined_metric_type = "ALBRequestCountPerTarget"
      resource_label         = "${var.alb_arn_suffix}/${var.target_group_arn_suffixes[each.key]}"
    }
  }
}
