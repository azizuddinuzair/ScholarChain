# S3 Vectors, behind the vector_backend switch. Default off: count and for_each are empty, so
# nothing is created. S3 Vectors is denied by an organization service control policy in the course
# account, so vector_backend = inprocess is final there; these definitions exist for a deployment
# where the switch is on. textKey is declared non-filterable before any v2 upload (Phase 9 report,
# step 3a risk 3). Encryption: SSE-S3 (AWS-managed).

resource "aws_s3vectors_vector_bucket" "this" {
  count = var.s3vectors_enabled ? 1 : 0

  vector_bucket_name = "${var.name_prefix}-vectors-${var.bucket_name_suffix}"

  encryption_configuration {
    sse_type = "AES256"
  }

  tags = { Name = "${var.name_prefix}-vectors-${var.bucket_name_suffix}" }
}

resource "aws_s3vectors_index" "this" {
  for_each = var.s3vectors_enabled ? toset(var.vector_index_names) : toset([])

  vector_bucket_name = aws_s3vectors_vector_bucket.this[0].vector_bucket_name
  index_name         = each.key
  data_type          = "float32"
  dimension          = var.vector_dimension
  distance_metric    = "cosine"

  metadata_configuration {
    non_filterable_metadata_keys = ["textKey", "textHash", "runId"]
  }

  tags = { Name = each.key }
}
