variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>); also the ECS cluster name."
  type        = string
}

variable "region" {
  description = "AWS Region (awslogs driver)."
  type        = string
}

variable "service_names" {
  description = "Service names."
  type        = list(string)
}

variable "fargate_services" {
  description = "Task size and task-count bounds per service (validated in the environment)."
  type = map(object({
    cpu       = number
    memory    = number
    min_tasks = number
    max_tasks = number
  }))
}

variable "image_uris" {
  description = "Full image URI (repository URL and immutable Git SHA tag) per service."
  type        = map(string)
}

variable "execution_role_arns" {
  description = "Task execution role ARN per service (iam module)."
  type        = map(string)
}

variable "task_role_arns" {
  description = "Task role ARN per service (iam module)."
  type        = map(string)
}

variable "subnet_ids" {
  description = "Public subnet IDs of the tasks (public IPs, no NAT gateway)."
  type        = list(string)
}

variable "security_group_ids" {
  description = "Security group ID per service (network module)."
  type        = map(string)
}

variable "container_ports" {
  description = "Container port per service."
  type        = map(number)
}

variable "target_group_arns" {
  description = "Target group ARN per API service; services without one get no load balancer."
  type        = map(string)
}

variable "environment" {
  description = "Plain environment variables per service (no secret values). Must not set the runtime_tuning names; this module adds them to every service."
  type        = map(map(string))

  validation {
    condition = alltrue([for s, env in var.environment : length(setintersection(toset(keys(env)), toset([
      "SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS",
      "SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS",
      "SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS",
      "SCHOLARCHAIN_API_MAX_THREADS",
    ]))) == 0])
    error_message = "environment must not set the runtime_tuning variable names; pass them through runtime_tuning."
  }
}

variable "runtime_tuning" {
  description = <<-EOT
    Graph read timeouts, synchronous query deadline and request pool size, passed to every service
    container as these environment overrides of config/scholarchain.conf (all three services load
    the same config and run its startup cross-checks, so all three get all four values):
      graph_timeout_ms         -> SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS (retrieval.graphTimeoutMs)
      neptune_query_timeout_ms -> SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS   (storage.neptune.queryTimeoutMs)
      synchronous_deadline_ms  -> SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS    (api.synchronousDeadlineMs)
      api_max_threads          -> SCHOLARCHAIN_API_MAX_THREADS            (api.threadPool.maxThreads)
    The defaults equal the config file values. The environment validates the ranges and the ALB
    idle timeout; this module re-checks the bounds and the startup cross-checks.
  EOT
  type = object({
    graph_timeout_ms         = number
    neptune_query_timeout_ms = number
    synchronous_deadline_ms  = number
    api_max_threads          = number
  })
  default = {
    graph_timeout_ms         = 5000
    neptune_query_timeout_ms = 5000
    synchronous_deadline_ms  = 15000
    api_max_threads          = 16
  }

  validation {
    condition = alltrue([for v in values(var.runtime_tuning) : floor(v) == v]) && (
      var.runtime_tuning.graph_timeout_ms >= 1000 && var.runtime_tuning.graph_timeout_ms <= 30000 &&
      var.runtime_tuning.neptune_query_timeout_ms >= 1000 && var.runtime_tuning.neptune_query_timeout_ms <= 30000 &&
      var.runtime_tuning.synchronous_deadline_ms >= 5000 && var.runtime_tuning.synchronous_deadline_ms <= 50000 &&
      var.runtime_tuning.api_max_threads >= 4 && var.runtime_tuning.api_max_threads <= 64
    )
    error_message = "runtime_tuning needs whole numbers: graph_timeout_ms and neptune_query_timeout_ms in 1000..30000, synchronous_deadline_ms in 5000..50000, api_max_threads in 4..64."
  }

  validation {
    condition     = var.runtime_tuning.graph_timeout_ms <= var.runtime_tuning.neptune_query_timeout_ms && var.runtime_tuning.graph_timeout_ms <= var.runtime_tuning.synchronous_deadline_ms
    error_message = "runtime_tuning.graph_timeout_ms must not exceed neptune_query_timeout_ms or synchronous_deadline_ms (the services refuse to start otherwise, ConfigLoader cross-checks)."
  }
}

variable "secrets" {
  description = "Secret environment variables per service: variable name -> SSM SecureString parameter ARN (resolved by ECS at task start; the value never enters Terraform)."
  type        = map(map(string))
}

variable "commands" {
  description = "Container command (arguments appended to the image entrypoint) per service; an empty list keeps the image default."
  type        = map(list(string))
}

variable "log_group_names" {
  description = "CloudWatch log group name per service (the execution roles are scoped to these names)."
  type        = map(string)
}

variable "log_retention_days" {
  description = "Log retention, days."
  type        = number
}

variable "readonly_root_filesystem" {
  description = "Run containers with a read-only root file system; /tmp is a writable task volume."
  type        = bool
}

variable "health_check_grace_period_seconds" {
  description = "Grace period before ALB health checks count against a new API task (the vector subset loads at start)."
  type        = number
}

variable "cpu_target_percent" {
  description = "Target-tracking ECS average CPU utilization, percent."
  type        = number
}

variable "request_count_targets" {
  description = "Target-tracking ALB requests per target per minute, per API service."
  type        = map(number)
}

variable "scale_out_cooldown_seconds" {
  description = "Target-tracking scale-out cooldown."
  type        = number
}

variable "scale_in_cooldown_seconds" {
  description = "Target-tracking scale-in cooldown."
  type        = number
}

variable "graph_loader" {
  description = "One-off graph-loader task (repair 01 ruling R4): public AWS CLI v2 image, task size, roles, and log group."
  type = object({
    image              = string
    cpu                = number
    memory             = number
    execution_role_arn = string
    task_role_arn      = string
    log_group_name     = string
  })
}

variable "alb_arn_suffix" {
  description = "ALB ARN suffix (ALBRequestCountPerTarget resource label)."
  type        = string
}

variable "target_group_arn_suffixes" {
  description = "Target group ARN suffix per API service (ALBRequestCountPerTarget resource label)."
  type        = map(string)
}
