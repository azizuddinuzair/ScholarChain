variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "engine_version" {
  description = "Pinned Neptune engine version."
  type        = string
}

variable "preferred_instance_classes" {
  description = "Instance classes in order of preference (smallest burstable only)."
  type        = list(string)
}

variable "port" {
  description = "Neptune port."
  type        = number
}

variable "query_timeout_ms" {
  description = "Server-side query timeout (neptune_query_timeout), ms."
  type        = number
}

variable "subnet_ids" {
  description = "Private subnet IDs for the subnet group."
  type        = list(string)
}

variable "security_group_id" {
  description = "Neptune security group ID."
  type        = string
}

variable "loader_role_arn" {
  description = "Bulk-loader role ARN attached to the cluster."
  type        = string
}

variable "deletion_protection" {
  description = "Cluster deletion protection."
  type        = bool
}

variable "skip_final_snapshot" {
  description = "Skip the final snapshot on cluster deletion."
  type        = bool
}

variable "backup_retention_days" {
  description = "Automated backup retention, days."
  type        = number
}

variable "audit_log_retention_days" {
  description = "Retention of the Neptune audit log group, days."
  type        = number
}
