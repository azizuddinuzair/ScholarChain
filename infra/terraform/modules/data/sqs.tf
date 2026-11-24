# Job queue and dead-letter queue. Replaces Step Functions: query-api enqueues, job-worker
# consumes, failed messages move to the dead-letter queue after maxReceiveCount deliveries. The SQS
# adapter refuses to start unless the main queue's redrive policy targets the configured
# dead-letter queue with maxReceiveCount = jobs.maxReceives, so both come from the same variable.
# Encryption at rest: SQS-managed SSE. In transit: queue policies deny non-TLS requests.

resource "aws_sqs_queue" "jobs_dlq" {
  name                       = "${var.name_prefix}-jobs-dlq"
  message_retention_seconds  = 1209600
  visibility_timeout_seconds = var.jobs_visibility_timeout_seconds
  sqs_managed_sse_enabled    = true

  tags = { Name = "${var.name_prefix}-jobs-dlq" }
}

resource "aws_sqs_queue" "jobs" {
  name                       = "${var.name_prefix}-jobs"
  message_retention_seconds  = 345600
  visibility_timeout_seconds = var.jobs_visibility_timeout_seconds
  receive_wait_time_seconds  = var.jobs_receive_wait_seconds
  sqs_managed_sse_enabled    = true

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.jobs_dlq.arn
    maxReceiveCount     = var.jobs_max_receives
  })

  tags = { Name = "${var.name_prefix}-jobs" }
}

resource "aws_sqs_queue_redrive_allow_policy" "jobs_dlq" {
  queue_url = aws_sqs_queue.jobs_dlq.id

  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.jobs.arn]
  })
}

data "aws_iam_policy_document" "sqs_tls_only" {
  for_each = {
    jobs     = aws_sqs_queue.jobs.arn
    jobs-dlq = aws_sqs_queue.jobs_dlq.arn
  }

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["sqs:*"]
    resources = [each.value]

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

resource "aws_sqs_queue_policy" "jobs" {
  queue_url = aws_sqs_queue.jobs.id
  policy    = data.aws_iam_policy_document.sqs_tls_only["jobs"].json
}

resource "aws_sqs_queue_policy" "jobs_dlq" {
  queue_url = aws_sqs_queue.jobs_dlq.id
  policy    = data.aws_iam_policy_document.sqs_tls_only["jobs-dlq"].json
}
