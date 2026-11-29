locals {
  name_prefix = "${var.project}-${var.environment}"

  account_id = data.aws_caller_identity.current.account_id
  region     = data.aws_region.current.region
  partition  = data.aws_partition.current.partition

  default_tags = {
    Course         = var.course
    Project        = var.project
    Environment    = var.environment
    Owner          = var.owner
    CostCenter     = var.cost_center
    ExpirationDate = var.expiration_date
    ManagedBy      = "terraform/infra/terraform/environments/course"
  }

  service_names = ["query-api", "evidence-graph-api", "job-worker"]

  # Key prefixes in the logs bucket (besides var.emr_log_prefix); no trailing slash.
  alb_log_prefix  = "alb"
  flow_log_prefix = "vpc-flow-logs"

  # EMR cluster shape for scripts/run-bounded-pipeline.sh, selected by the emr_mode switch
  # (resume 01 ruling R3). On-demand instances only.
  emr_instance_vcpus = { "m5.large" = 2, "m6i.large" = 2, "m7i.large" = 2, "m5.xlarge" = 4, "m6i.xlarge" = 4, "m7i.xlarge" = 4 }
  emr_shape = var.emr_mode == "multi-node" ? {
    primary_instance_type = var.emr_primary_instance_type
    core_instance_type    = var.emr_core_instance_type
    core_instance_count   = var.emr_core_instance_count
    total_vcpus           = local.emr_instance_vcpus[var.emr_primary_instance_type] + var.emr_core_instance_count * local.emr_instance_vcpus[var.emr_core_instance_type]
    } : {
    primary_instance_type = var.emr_single_node_instance_type
    core_instance_type    = null
    core_instance_count   = 0
    total_vcpus           = local.emr_instance_vcpus[var.emr_single_node_instance_type]
  }

  # One log group per service (created in step 2); the execution role is scoped to these names.
  log_group_names = { for s in local.service_names : s => "/${var.project}/${var.environment}/${s}" }

  # One-off graph-loader task (repair 01 ruling R4).
  graph_loader_log_group_name = "/${var.project}/${var.environment}/graph-loader"

  # Stateful safety: explicit overrides win, otherwise derived from cleanup_mode.
  deletion_protection         = coalesce(var.deletion_protection, !var.cleanup_mode)
  neptune_skip_final_snapshot = coalesce(var.neptune_skip_final_snapshot, var.cleanup_mode)

  # Switch values as the services read them: environment variable names from
  # config/scholarchain.conf (scholarchain.switches, config-v8). Used by the task definitions
  # in step 2.
  service_switch_env = {
    SCHOLARCHAIN_VECTOR_BACKEND                  = var.vector_backend
    SCHOLARCHAIN_LLM_PROVIDER                    = var.llm_provider
    SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER        = var.embedding_provider
    SCHOLARCHAIN_EMR_MODE                        = var.emr_mode
    SCHOLARCHAIN_BUDGETS_ENABLED                 = tostring(var.budgets_enabled)
    SCHOLARCHAIN_GRAPH_BACKEND                   = var.graph_backend
    SCHOLARCHAIN_STORES                          = var.stores
    SCHOLARCHAIN_QUEUE                           = var.queue
    SCHOLARCHAIN_JOBS_VISIBILITY_TIMEOUT_SECONDS = tostring(var.jobs_visibility_timeout_seconds)
    SCHOLARCHAIN_JOBS_MAX_RECEIVES               = tostring(var.jobs_max_receives)
  }

  api_ports = {
    "query-api"          = var.service_ports.query_api
    "evidence-graph-api" = var.service_ports.evidence_graph_api
  }
  container_ports = merge(local.api_ports, { "job-worker" = var.service_ports.job_worker })

  # Services that run the query workflow (LLM, embeddings, queue).
  workflow_services = ["query-api", "job-worker"]

  # ----------------------------------------------------------------------------------------------
  # Task environment (no secret values). Every name below is read by the services: config keys with
  # a ${?VAR} override in config/scholarchain.conf, the environment-only live targets listed there
  # (AWS_REGION, bucket names, Neptune endpoint, queue names), JAVA_TOOL_OPTIONS (read by the JVM),
  # or the paid-call confirmation SCHOLARCHAIN_EMBEDDING_MODEL_ID (ConfigKeys.scala). The compute
  # module adds the four runtime_tuning names (graph timeouts, sync deadline, pool size) to every
  # service; see main.tf and modules/compute/variables.tf.
  # ----------------------------------------------------------------------------------------------

  common_env = merge(
    local.service_switch_env,
    {
      SCHOLARCHAIN_ENVIRONMENT             = var.environment
      AWS_REGION                           = local.region
      SCHOLARCHAIN_API_BIND_HOST           = "0.0.0.0"
      SCHOLARCHAIN_QUERY_API_PORT          = tostring(var.service_ports.query_api)
      SCHOLARCHAIN_EVIDENCE_GRAPH_API_PORT = tostring(var.service_ports.evidence_graph_api)
      SCHOLARCHAIN_JOB_WORKER_PORT         = tostring(var.service_ports.job_worker)

      # The S3 adapter needs all four bucket names; raw, curated, and graph share the data bucket.
      SCHOLARCHAIN_RAW_BUCKET     = module.data.bucket_names["data"]
      SCHOLARCHAIN_CURATED_BUCKET = module.data.bucket_names["data"]
      SCHOLARCHAIN_GRAPH_BUCKET   = module.data.bucket_names["data"]
      SCHOLARCHAIN_RAG_BUCKET     = module.data.bucket_names["rag"]

      # Read-only graph access; the services never bulk-load, so no loader role ARN is passed.
      SCHOLARCHAIN_NEPTUNE_ENDPOINT = module.neptune.endpoint
      SCHOLARCHAIN_NEPTUNE_PORT     = tostring(var.neptune_port)

      # The live DynamoDB adapter refuses to start unless all five contract tables are named; the
      # idempotency and job stores need the two service tables.
      SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE        = module.data.dynamodb_table_names["run-ledger"]
      SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE = module.data.dynamodb_table_names["entity-link-cache"]
      SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE     = module.data.dynamodb_table_names["query-session"]
      SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE   = module.data.dynamodb_table_names["evidence-bundle"]
      SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE = module.data.dynamodb_table_names["artifact-registry"]
      SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE       = module.data.dynamodb_table_names["idempotency"]
      SCHOLARCHAIN_DYNAMODB_JOBS_TABLE              = module.data.dynamodb_table_names["jobs"]

      # The vector subset (and, through it, the graph run ID) is read from the RAG bucket.
      SCHOLARCHAIN_VECTOR_SUBSET_SOURCE = "s3"
      SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY = var.vector_subset_s3_key

      # Per-process ledgers on the writable /tmp task volume (ephemeral; see the step 2 report).
      SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT = "/tmp/scholarchain/runtime"

      # Heap from the task size, never a hardcoded -Xmx; exit on OutOfMemoryError so ECS replaces
      # the task.
      JAVA_TOOL_OPTIONS = "-XX:MaxRAMPercentage=${var.jvm_max_ram_percent} -XX:+ExitOnOutOfMemoryError"
    },
    { for k, v in { SCHOLARCHAIN_VECTOR_BUCKET = try(module.data.vector_bucket.name, "") } : k => v if var.vector_backend == "s3vectors" },
  )

  workflow_env = merge(
    {
      SCHOLARCHAIN_LLM_MODEL_ID                = var.llm_model_id
      SCHOLARCHAIN_EMBEDDING_MODEL_ID          = var.embedding_model_id
      SCHOLARCHAIN_JOBS_QUEUE_NAME             = module.data.jobs_queue.name
      SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME = module.data.jobs_dlq.name
    },
    { for k, v in { SCHOLARCHAIN_BEDROCK_MODEL_ID = var.bedrock_model_id } : k => v if var.llm_provider == "bedrock" },
  )

  service_env = {
    "query-api" = merge(local.common_env, local.workflow_env)
    # Phase 14 pre-flight R2: evidence-graph-api alone gets the raised per-token rate limit for the
    # load test, through the ${?SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE} override of
    # api.rateLimit.requestsPerMinutePerToken. query-api keeps the config default.
    "evidence-graph-api" = merge(local.common_env, {
      SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE = tostring(var.evidence_graph_api_rate_limit_per_minute)
    })
    "job-worker" = merge(local.common_env, local.workflow_env, {
      # Human addendum 2026-11-23: 20 s long polling, so idle workers do not spin.
      SCHOLARCHAIN_JOBS_RECEIVE_WAIT_SECONDS = tostring(var.jobs_receive_wait_seconds)
    })
  }

  # Secret environment variable name per secret key (config: llm.apiKeyEnvVar,
  # embedding.apiKeyEnvVar, api.auth.tokenEnvVar).
  secret_env_names = {
    anthropic_api_key = "SCHOLARCHAIN_ANTHROPIC_API_KEY"
    voyage_api_key    = "SCHOLARCHAIN_VOYAGE_API_KEY"
    api_token         = "SCHOLARCHAIN_API_TOKEN"
  }

  # Exactly the parameters each execution role may read (iam module), by ARN.
  service_secrets = { for s, params in module.iam.service_secret_parameter_arns : s => {
    for k, arn in params : local.secret_env_names[k] => arn
  } }

  # Arguments appended to the image entrypoint. evidence-graph-api takes no arguments.
  llm_cap_args = ["--cap-dollars", format("%.2f", var.llm_task_caps.cap_dollars), "--cap-calls", tostring(var.llm_task_caps.cap_calls)]
  service_commands = {
    "query-api"          = local.llm_cap_args
    "job-worker"         = local.llm_cap_args
    "evidence-graph-api" = []
  }

  image_uris = { for s in local.service_names : s => "${module.data.ecr_repositories[s].url}:${var.image_tags[s]}" }
}
