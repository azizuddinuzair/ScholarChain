variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "account_id" {
  description = "AWS account ID (from data.aws_caller_identity; never hardcoded)."
  type        = string
}

variable "region" {
  description = "AWS Region."
  type        = string
}

variable "partition" {
  description = "AWS partition."
  type        = string
}

variable "bucket_arns" {
  description = "Bucket ARN per purpose (data, rag, evidence, logs)."
  type        = map(string)
}

variable "dynamodb_table_arns" {
  description = "DynamoDB table ARN per table key."
  type        = map(string)
}

variable "jobs_queue_arn" {
  description = "Jobs queue ARN."
  type        = string
}

variable "jobs_dlq_arn" {
  description = "Jobs dead-letter queue ARN."
  type        = string
}

variable "ecr_repository_arns" {
  description = "ECR repository ARN per service."
  type        = map(string)
}

variable "log_group_names" {
  description = "CloudWatch log group name per service (created in step 2)."
  type        = map(string)
}

variable "ssm_parameter_names" {
  description = "SecureString parameter names (never values)."
  type = object({
    anthropic_api_key = string
    voyage_api_key    = string
    api_token         = string
  })
}

variable "neptune_cluster_resource_id" {
  description = "Neptune cluster resource ID (scopes neptune-db actions)."
  type        = string
}

variable "neptune_load_prefix" {
  description = "Key prefix of the Neptune bulk-load files in the data bucket."
  type        = string
}

variable "graph_loader_log_group_name" {
  description = "CloudWatch log group name of the one-off graph-loader task (its execution role is scoped to it)."
  type        = string
}

variable "emr_log_prefix" {
  description = "Key prefix of EMR logs in the logs bucket."
  type        = string
}

variable "llm_provider" {
  description = "Runtime LLM provider switch; bedrock adds a scoped bedrock:InvokeModel grant."
  type        = string
}

variable "bedrock_model_id" {
  description = "Bedrock model ID used to scope bedrock:InvokeModel."
  type        = string
}

variable "vector_bucket_arn" {
  description = "S3 Vectors bucket ARN, or null when the switch is off."
  type        = string
  default     = null
}
