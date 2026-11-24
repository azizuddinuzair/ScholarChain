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
  description = "Plain environment variables per service (no secret values)."
  type        = map(map(string))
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
