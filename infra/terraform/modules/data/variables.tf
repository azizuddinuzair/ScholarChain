variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "bucket_name_suffix" {
  description = "Globally unique bucket name suffix."
  type        = string
}

variable "deletion_protection" {
  description = "DynamoDB deletion protection."
  type        = bool
}

variable "ecr_force_delete" {
  description = "Allow terraform destroy to delete ECR repositories that still hold images (cleanup mode only)."
  type        = bool
}

variable "emr_log_prefix" {
  description = "Key prefix of EMR logs in the logs bucket."
  type        = string
}

variable "account_id" {
  description = "Account ID (from aws_caller_identity; scopes the log-delivery statements)."
  type        = string
}

variable "region" {
  description = "AWS Region (scopes the flow-log delivery statements)."
  type        = string
}

variable "partition" {
  description = "AWS partition."
  type        = string
}

variable "alb_log_prefix" {
  description = "Key prefix of the ALB access logs in the logs bucket (no trailing slash)."
  type        = string
}

variable "flow_log_prefix" {
  description = "Key prefix of the VPC flow logs in the logs bucket (no trailing slash)."
  type        = string
}

variable "log_object_expiration_days" {
  description = "Days after which objects in the logs bucket expire."
  type        = number
  default     = 14
}

variable "evidence_noncurrent_expiration_days" {
  description = "Days after which noncurrent object versions in the evidence bucket expire."
  type        = number
  default     = 90
}

variable "jobs_visibility_timeout_seconds" {
  description = "Visibility timeout of the jobs queue."
  type        = number
}

variable "jobs_max_receives" {
  description = "maxReceiveCount of the jobs queue redrive policy."
  type        = number
}

variable "jobs_receive_wait_seconds" {
  description = "ReceiveMessageWaitTimeSeconds of the jobs queue (long polling)."
  type        = number
}

variable "service_names" {
  description = "Service names; one ECR repository each."
  type        = list(string)
}

variable "s3vectors_enabled" {
  description = "Create the S3 Vectors bucket and indexes (vector_backend = s3vectors). Off creates nothing."
  type        = bool
}

variable "vector_index_names" {
  description = "S3 Vectors index names (config/scholarchain.conf, storage.s3Vectors.indexes; file-only)."
  type        = list(string)
  default = [
    "researcher-profile-v1",
    "collaboration-community-v1",
    "paper-abstract-v1",
    "collaboration-path-v1",
    "topic-institution-summary-v1",
  ]
}

variable "vector_dimension" {
  description = "Embedding dimension (config/scholarchain.conf, embedding.dimension)."
  type        = number
  default     = 1024
}
