output "bucket_names" {
  description = "Bucket name per purpose (data, rag, evidence, logs)."
  value       = { for k, b in aws_s3_bucket.this : k => b.id }
}

output "bucket_arns" {
  description = "Bucket ARN per purpose."
  value       = { for k, b in aws_s3_bucket.this : k => b.arn }
}

output "log_delivery" {
  description = "Logs bucket name and ARN for ALB access logs and VPC flow logs. Read from the bucket policy resource, so consumers are created after the delivery permissions exist."
  value = {
    bucket     = aws_s3_bucket_policy.tls_only["logs"].bucket
    bucket_arn = "arn:${var.partition}:s3:::${aws_s3_bucket_policy.tls_only["logs"].bucket}"
  }
}

output "dynamodb_table_names" {
  description = "DynamoDB table name per table key."
  value       = { for k, t in aws_dynamodb_table.this : k => t.name }
}

output "dynamodb_table_arns" {
  description = "DynamoDB table ARN per table key."
  value       = { for k, t in aws_dynamodb_table.this : k => t.arn }
}

output "jobs_queue" {
  description = "Jobs queue name, URL, and ARN."
  value = {
    name = aws_sqs_queue.jobs.name
    url  = aws_sqs_queue.jobs.id
    arn  = aws_sqs_queue.jobs.arn
  }
}

output "jobs_dlq" {
  description = "Jobs dead-letter queue name, URL, and ARN."
  value = {
    name = aws_sqs_queue.jobs_dlq.name
    url  = aws_sqs_queue.jobs_dlq.id
    arn  = aws_sqs_queue.jobs_dlq.arn
  }
}

output "ecr_repositories" {
  description = "ECR repository URL and ARN per service."
  value = { for k, r in aws_ecr_repository.service : k => {
    url  = r.repository_url
    arn  = r.arn
    name = r.name
  } }
}

output "vector_bucket" {
  description = "S3 Vectors bucket name and ARN, or null when vector_backend is not s3vectors."
  value = var.s3vectors_enabled ? {
    name = aws_s3vectors_vector_bucket.this[0].vector_bucket_name
    arn  = aws_s3vectors_vector_bucket.this[0].vector_bucket_arn
  } : null
}
