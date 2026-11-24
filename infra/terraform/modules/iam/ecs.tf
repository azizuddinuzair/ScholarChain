# ECS roles. Runtime identities only; nothing here is usable for deployment (the bootstrap
# identity runs Terraform and scripts/package.sh; it is not defined in Terraform).
#
# - One task EXECUTION role per service: pull that service's image, write that service's log
#   group, and read only the SecureString parameters that service needs (by name). The parameters
#   use the AWS-managed aws/ssm key, so no kms:Decrypt grant is needed.
# - One TASK role per service: exactly the data-plane actions the service code calls (storage
#   adapters in modules/storage, wired by modules/services ServiceRuntime), on exactly the project
#   resources it uses. Graph access is read-only.
# - One task role and one execution role for the one-off graph-loader task (Neptune sits in private
#   subnets with no path from the workstation, so the bulk-load call must run inside the VPC).

locals {
  services = ["query-api", "evidence-graph-api", "job-worker"]

  ssm_arn = { for k, n in var.ssm_parameter_names : k => "arn:${var.partition}:ssm:${var.region}:${var.account_id}:parameter${n}" }

  # Secrets each service needs: the LLM and embedding keys only where the workflow runs.
  service_secrets = {
    "query-api"          = ["anthropic_api_key", "voyage_api_key", "api_token"]
    "job-worker"         = ["anthropic_api_key", "voyage_api_key", "api_token"]
    "evidence-graph-api" = ["api_token"]
  }

  log_group_arn = { for s, n in var.log_group_names : s => "arn:${var.partition}:logs:${var.region}:${var.account_id}:log-group:${n}" }

  neptune_db_arn = "arn:${var.partition}:neptune-db:${var.region}:${var.account_id}:${var.neptune_cluster_resource_id}/*"

  audit_tables   = [var.dynamodb_table_arns["query-session"], var.dynamodb_table_arns["evidence-bundle"]]
  service_tables = [var.dynamodb_table_arns["idempotency"], var.dynamodb_table_arns["jobs"]]

  bedrock_enabled = var.llm_provider == "bedrock" && var.bedrock_model_id != ""
  # Cross-Region inference profile IDs (for example us.<model>) need the profile ARN plus the
  # underlying foundation model in the profile's Regions; a plain model ID needs the model ARN.
  bedrock_is_profile = can(regex("^(us|eu|apac|global)\\.", var.bedrock_model_id))
  bedrock_resources = local.bedrock_enabled ? (local.bedrock_is_profile ? [
    "arn:${var.partition}:bedrock:${var.region}:${var.account_id}:inference-profile/${var.bedrock_model_id}",
    "arn:${var.partition}:bedrock:*::foundation-model/${replace(var.bedrock_model_id, "/^(us|eu|apac|global)\\./", "")}",
    ] : [
    "arn:${var.partition}:bedrock:${var.region}::foundation-model/${var.bedrock_model_id}",
  ]) : []

  s3vectors_enabled = var.vector_bucket_arn != null
}

data "aws_iam_policy_document" "ecs_tasks_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${var.partition}:ecs:${var.region}:${var.account_id}:*"]
    }
  }
}

# ------------------------------------------------------------------------------------------------
# Execution roles
# ------------------------------------------------------------------------------------------------

resource "aws_iam_role" "execution" {
  for_each = toset(local.services)

  name               = "${var.name_prefix}-${each.key}-execution"
  description        = "ECS task execution role of ${each.key}: image pull, logs, named SSM parameters"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_trust.json

  tags = { Name = "${var.name_prefix}-${each.key}-execution", Service = each.key }
}

data "aws_iam_policy_document" "execution" {
  for_each = toset(local.services)

  statement {
    sid = "EcrAuthToken"
    # ecr:GetAuthorizationToken does not support resource-level permissions; "*" is required.
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid       = "EcrPullOwnRepository"
    actions   = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
    resources = [var.ecr_repository_arns[each.key]]
  }

  statement {
    sid       = "WriteOwnLogGroup"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${local.log_group_arn[each.key]}:log-stream:*"]
  }

  statement {
    sid       = "ReadNamedSecureStrings"
    actions   = ["ssm:GetParameters"]
    resources = [for k in local.service_secrets[each.key] : local.ssm_arn[k]]
  }
}

resource "aws_iam_role_policy" "execution" {
  for_each = toset(local.services)

  name   = "execution"
  role   = aws_iam_role.execution[each.key].id
  policy = data.aws_iam_policy_document.execution[each.key].json
}

# ------------------------------------------------------------------------------------------------
# Task roles
# ------------------------------------------------------------------------------------------------

resource "aws_iam_role" "task" {
  for_each = toset(local.services)

  name               = "${var.name_prefix}-${each.key}-task"
  description        = "Runtime task role of ${each.key}"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_trust.json

  tags = { Name = "${var.name_prefix}-${each.key}-task", Service = each.key }
}

# query-api: runs the workflow synchronously (graph read, vector subset and texts from the RAG
# bucket, audit write), owns idempotency and job records, and enqueues jobs.
data "aws_iam_policy_document" "task_query_api" {
  statement {
    sid       = "ServiceTables"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = local.service_tables
  }

  statement {
    sid = "AuditTablesReadWrite"
    # BatchWriteItem: the audit store writes evidence-bundle rows in batches
    # (KeyValueTable.putAll). DynamoDB authorizes BatchWriteItem as one action.
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query", "dynamodb:BatchGetItem", "dynamodb:BatchWriteItem"]
    resources = local.audit_tables
  }

  statement {
    sid       = "EnqueueJobs"
    actions   = ["sqs:SendMessage", "sqs:GetQueueUrl", "sqs:GetQueueAttributes"]
    resources = [var.jobs_queue_arn]
  }

  statement {
    sid       = "CheckDeadLetterQueue"
    actions   = ["sqs:GetQueueUrl", "sqs:GetQueueAttributes"]
    resources = [var.jobs_dlq_arn]
  }

  statement {
    sid       = "ReadRagObjects"
    actions   = ["s3:GetObject"]
    resources = ["${var.bucket_arns["rag"]}/*"]
  }

  statement {
    sid       = "ListRagBucket"
    actions   = ["s3:ListBucket"]
    resources = [var.bucket_arns["rag"]]
  }

  statement {
    sid       = "NeptuneReadOnly"
    actions   = ["neptune-db:connect", "neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_db_arn]
  }

  dynamic "statement" {
    for_each = local.bedrock_enabled ? [1] : []
    content {
      sid       = "BedrockInvokeConfiguredModel"
      actions   = ["bedrock:InvokeModel"]
      resources = local.bedrock_resources
    }
  }

  dynamic "statement" {
    for_each = local.s3vectors_enabled ? [1] : []
    content {
      sid       = "S3VectorsQuery"
      actions   = ["s3vectors:QueryVectors", "s3vectors:GetVectors"]
      resources = ["${var.vector_bucket_arn}/index/*"]
    }
  }
}

# job-worker: consumes jobs (and dead letters), runs the workflow, writes job records, answers,
# idempotency completion, and audits.
data "aws_iam_policy_document" "task_job_worker" {
  statement {
    sid       = "ServiceTables"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = local.service_tables
  }

  statement {
    sid       = "AuditTablesReadWrite"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query", "dynamodb:BatchGetItem", "dynamodb:BatchWriteItem"]
    resources = local.audit_tables
  }

  statement {
    sid       = "ConsumeJobsAndDeadLetters"
    actions   = ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:GetQueueUrl", "sqs:GetQueueAttributes"]
    resources = [var.jobs_queue_arn, var.jobs_dlq_arn]
  }

  statement {
    sid       = "ReadRagObjects"
    actions   = ["s3:GetObject"]
    resources = ["${var.bucket_arns["rag"]}/*"]
  }

  statement {
    sid       = "ListRagBucket"
    actions   = ["s3:ListBucket"]
    resources = [var.bucket_arns["rag"]]
  }

  statement {
    sid       = "NeptuneReadOnly"
    actions   = ["neptune-db:connect", "neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_db_arn]
  }

  dynamic "statement" {
    for_each = local.bedrock_enabled ? [1] : []
    content {
      sid       = "BedrockInvokeConfiguredModel"
      actions   = ["bedrock:InvokeModel"]
      resources = local.bedrock_resources
    }
  }

  dynamic "statement" {
    for_each = local.s3vectors_enabled ? [1] : []
    content {
      sid       = "S3VectorsQuery"
      actions   = ["s3vectors:QueryVectors", "s3vectors:GetVectors"]
      resources = ["${var.vector_bucket_arn}/index/*"]
    }
  }
}

# evidence-graph-api: graph reads and audit reads only (it never calls the LLM or the queue). It
# reads the vector subset manifest from the RAG bucket to learn the graph run ID
# (LocalGraphMain.graphRunFromSubset).
data "aws_iam_policy_document" "task_evidence_graph_api" {
  statement {
    sid       = "AuditTablesReadOnly"
    actions   = ["dynamodb:GetItem", "dynamodb:Query", "dynamodb:BatchGetItem"]
    resources = local.audit_tables
  }

  statement {
    sid       = "ReadRagObjects"
    actions   = ["s3:GetObject"]
    resources = ["${var.bucket_arns["rag"]}/*"]
  }

  statement {
    sid       = "ListRagBucket"
    actions   = ["s3:ListBucket"]
    resources = [var.bucket_arns["rag"]]
  }

  statement {
    sid       = "NeptuneReadOnly"
    actions   = ["neptune-db:connect", "neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_db_arn]
  }
}

locals {
  task_policies = {
    "query-api"          = data.aws_iam_policy_document.task_query_api.json
    "job-worker"         = data.aws_iam_policy_document.task_job_worker.json
    "evidence-graph-api" = data.aws_iam_policy_document.task_evidence_graph_api.json
  }
}

resource "aws_iam_role_policy" "task" {
  for_each = toset(local.services)

  name   = "runtime"
  role   = aws_iam_role.task[each.key].id
  policy = local.task_policies[each.key]
}

# ------------------------------------------------------------------------------------------------
# One-off graph-loader task (repair 01 ruling R4; run inside the VPC by scripts/load-graph.sh; no
# ECS service). The task only starts and polls Neptune loader jobs: neptune-db:connect,
# StartLoaderJob and GetLoaderJobStatus on the cluster. It reads no S3 object itself; Neptune reads
# the load files with the cluster's loader role (neptune.tf), which reads only the load-file prefix.
# ------------------------------------------------------------------------------------------------

resource "aws_iam_role" "neptune_load_task" {
  name               = "${var.name_prefix}-neptune-load-task"
  description        = "One-off graph-loader ECS task: starts and polls Neptune loader jobs only"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_trust.json

  tags = { Name = "${var.name_prefix}-neptune-load-task" }
}

data "aws_iam_policy_document" "neptune_load_task" {
  statement {
    sid       = "NeptuneBulkLoad"
    actions   = ["neptune-db:connect", "neptune-db:StartLoaderJob", "neptune-db:GetLoaderJobStatus"]
    resources = [local.neptune_db_arn]
  }
}

# Execution role of the graph-loader task: writes its own log group only. The image comes from the
# public ECR gallery (anonymous pull), so no ECR permission and no SSM parameter is granted.
resource "aws_iam_role" "graph_loader_execution" {
  name               = "${var.name_prefix}-graph-loader-execution"
  description        = "ECS task execution role of the one-off graph-loader task: its log group only"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_trust.json

  tags = { Name = "${var.name_prefix}-graph-loader-execution" }
}

data "aws_iam_policy_document" "graph_loader_execution" {
  statement {
    sid       = "WriteOwnLogGroup"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["arn:${var.partition}:logs:${var.region}:${var.account_id}:log-group:${var.graph_loader_log_group_name}:log-stream:*"]
  }
}

resource "aws_iam_role_policy" "graph_loader_execution" {
  name   = "execution"
  role   = aws_iam_role.graph_loader_execution.id
  policy = data.aws_iam_policy_document.graph_loader_execution.json
}

resource "aws_iam_role_policy" "neptune_load_task" {
  name   = "neptune-load"
  role   = aws_iam_role.neptune_load_task.id
  policy = data.aws_iam_policy_document.neptune_load_task.json
}
