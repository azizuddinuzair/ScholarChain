# S3 buckets. All: public access blocked, bucket-owner-enforced ownership (no ACLs), SSE-S3
# (AWS-managed keys, no customer-managed KMS key), TLS-only bucket policy (aws:SecureTransport),
# and abort of incomplete multipart uploads. force_destroy stays false: scripts/cleanup.sh empties
# the buckets (versions included) after scripts/archive-evidence.sh has run, before terraform
# destroy.
#
#   data      raw inputs (raw/), job jars and config (artifacts/), Hadoop outputs (hadoop/),
#             ER decisions (er-decisions/), graph outputs (graph/), Neptune load files
#             (neptune-load/). SCHOLARCHAIN_RAW_BUCKET, _CURATED_BUCKET and _GRAPH_BUCKET all name
#             this bucket; the storage code separates them by key prefix.
#   rag       RAG semantic texts and the in-process vector subset snapshot
#             (SCHOLARCHAIN_RAG_BUCKET).
#   evidence  evidence and archive (scripts/archive-evidence.sh); versioned.
#   logs      EMR logs (EMR log prefix), ALB access logs (alb_log_prefix), and VPC flow logs
#             (flow_log_prefix); objects expire.

locals {
  buckets = {
    data     = "${var.name_prefix}-data-${var.bucket_name_suffix}"
    rag      = "${var.name_prefix}-rag-${var.bucket_name_suffix}"
    evidence = "${var.name_prefix}-evidence-${var.bucket_name_suffix}"
    logs     = "${var.name_prefix}-logs-${var.bucket_name_suffix}"
  }
}

resource "aws_s3_bucket" "this" {
  for_each = local.buckets

  bucket        = each.value
  force_destroy = false

  tags = { Name = each.value, Purpose = each.key }
}

resource "aws_s3_bucket_public_access_block" "this" {
  for_each = aws_s3_bucket.this

  bucket                  = each.value.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  for_each = aws_s3_bucket.this

  bucket = each.value.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "this" {
  for_each = aws_s3_bucket.this

  bucket = each.value.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_versioning" "evidence" {
  bucket = aws_s3_bucket.this["evidence"].id

  versioning_configuration {
    status = "Enabled"
  }
}

data "aws_iam_policy_document" "tls_only" {
  for_each = aws_s3_bucket.this

  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]
    resources = [
      each.value.arn,
      "${each.value.arn}/*",
    ]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

# Logs bucket: the TLS-only statement plus log delivery, each limited to its own key prefix under
# AWSLogs/<this account>/:
#   - ALB access logs (prefix alb_log_prefix): the Region's Elastic Load Balancing account (Regions
#     opened before August 2022, such as us-east-2) and the logdelivery.elasticloadbalancing service
#     principal (newer Regions); s3:PutObject only.
#   - VPC flow logs (prefix flow_log_prefix): delivery.logs.amazonaws.com, s3:PutObject and
#     s3:GetBucketAcl, only for log sources in this account and Region (aws:SourceAccount,
#     aws:SourceArn).
data "aws_elb_service_account" "this" {}

data "aws_iam_policy_document" "logs" {
  source_policy_documents = [data.aws_iam_policy_document.tls_only["logs"].json]

  statement {
    sid       = "AlbAccessLogsElbAccount"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.this["logs"].arn}/${var.alb_log_prefix}/AWSLogs/${var.account_id}/*"]

    principals {
      type        = "AWS"
      identifiers = [data.aws_elb_service_account.this.arn]
    }
  }

  statement {
    sid       = "AlbAccessLogsDeliveryService"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.this["logs"].arn}/${var.alb_log_prefix}/AWSLogs/${var.account_id}/*"]

    principals {
      type        = "Service"
      identifiers = ["logdelivery.elasticloadbalancing.amazonaws.com"]
    }
  }

  statement {
    sid       = "FlowLogsWrite"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.this["logs"].arn}/${var.flow_log_prefix}/AWSLogs/${var.account_id}/*"]

    principals {
      type        = "Service"
      identifiers = ["delivery.logs.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "s3:x-amz-acl"
      values   = ["bucket-owner-full-control"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${var.partition}:logs:${var.region}:${var.account_id}:*"]
    }
  }

  statement {
    sid       = "FlowLogsAclCheck"
    effect    = "Allow"
    actions   = ["s3:GetBucketAcl"]
    resources = [aws_s3_bucket.this["logs"].arn]

    principals {
      type        = "Service"
      identifiers = ["delivery.logs.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${var.partition}:logs:${var.region}:${var.account_id}:*"]
    }
  }
}

resource "aws_s3_bucket_policy" "tls_only" {
  for_each = aws_s3_bucket.this

  bucket = each.value.id
  policy = each.key == "logs" ? data.aws_iam_policy_document.logs.json : data.aws_iam_policy_document.tls_only[each.key].json

  # The public access block must exist first so the policy can never be evaluated as public.
  depends_on = [aws_s3_bucket_public_access_block.this]
}

resource "aws_s3_bucket_lifecycle_configuration" "abort_multipart" {
  for_each = { for k, b in aws_s3_bucket.this : k => b if contains(["data", "rag"], k) }

  bucket = each.value.id

  rule {
    id     = "abort-incomplete-multipart-uploads"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "evidence" {
  bucket = aws_s3_bucket.this["evidence"].id

  rule {
    id     = "expire-noncurrent-versions"
    status = "Enabled"

    filter {}

    noncurrent_version_expiration {
      noncurrent_days = var.evidence_noncurrent_expiration_days
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }

  depends_on = [aws_s3_bucket_versioning.evidence]
}

resource "aws_s3_bucket_lifecycle_configuration" "logs" {
  bucket = aws_s3_bucket.this["logs"].id

  rule {
    id     = "expire-logs"
    status = "Enabled"

    filter {}

    expiration {
      days = var.log_object_expiration_days
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}
