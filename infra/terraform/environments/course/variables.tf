# Input variables of the course environment: identity and tags, deployment switches, capacity
# bounds, stateful-safety settings, and secret parameter NAMES (never values).
#
# Switch values reach the services as environment variables whose names come from
# config/scholarchain.conf (config-v8); the mapping lives in locals.tf (local.service_switch_env).

# ------------------------------------------------------------------------------------------------
# Identity, Region, and tags
# ------------------------------------------------------------------------------------------------

variable "aws_region" {
  description = "AWS Region of the environment (resume 01 ruling R1: us-east-2, the only Region the organization policy allows this account). It reaches the services as AWS_REGION and the scripts through the region output."
  type        = string
  default     = "us-east-2"

  validation {
    condition     = can(regex("^[a-z]{2}(-[a-z]+)+-[0-9]$", var.aws_region))
    error_message = "aws_region must be an AWS Region code such as us-east-2."
  }
}

variable "availability_zone_ids" {
  description = "The two Availability Zone IDs the VPC uses (an allowlist, so the AZ set never changes when AWS adds a zone). Defaults are us-east-2 zone IDs; set them together with aws_region."
  type        = list(string)
  default     = ["use2-az1", "use2-az2"]

  validation {
    condition     = length(var.availability_zone_ids) == 2 && length(distinct(var.availability_zone_ids)) == 2 && alltrue([for z in var.availability_zone_ids : can(regex("^[a-z]{2,4}[0-9]-az[0-9]+$", z))])
    error_message = "availability_zone_ids must list two different zone IDs such as use2-az1."
  }
}

variable "project" {
  description = "Project tag value and resource name prefix (lower case)."
  type        = string
  default     = "scholarchain"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,19}$", var.project))
    error_message = "project must be 2-20 lower-case letters, digits, or hyphens, starting with a letter."
  }
}

variable "environment" {
  description = "Environment name; also the value of SCHOLARCHAIN_ENVIRONMENT in the services."
  type        = string
  default     = "course"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,15}$", var.environment))
    error_message = "environment must be 2-16 lower-case letters, digits, or hyphens, starting with a letter."
  }
}

variable "course" {
  description = "Course tag value."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9 ._:/=+@-]{0,127}$", var.course))
    error_message = "course must be 1-128 tag-safe characters."
  }
}

variable "owner" {
  description = "Owner tag value (a person or team name, not an e-mail address or account ID)."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9 ._:/=+-]{0,127}$", var.owner))
    error_message = "owner must be 1-128 tag-safe characters (no @)."
  }
}

variable "cost_center" {
  description = "CostCenter tag value."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9 ._:/=+@-]{0,127}$", var.cost_center))
    error_message = "cost_center must be 1-128 tag-safe characters."
  }
}

variable "expiration_date" {
  description = "ExpirationDate tag (YYYY-MM-DD): the date by which scripts/cleanup.sh must have removed the environment."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$", var.expiration_date)) && can(formatdate("YYYY-MM-DD", "${var.expiration_date}T00:00:00Z"))
    error_message = "expiration_date must be a calendar date in the form YYYY-MM-DD."
  }
}

variable "bucket_name_suffix" {
  description = "Globally unique suffix of every S3 bucket name (lower case). Not an account ID."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{2,18}[a-z0-9]$", var.bucket_name_suffix)) && !can(regex("^[0-9]{12}$", var.bucket_name_suffix))
    error_message = "bucket_name_suffix must be 4-20 lower-case letters, digits, or hyphens, and must not be a 12-digit account ID."
  }
}

# ------------------------------------------------------------------------------------------------
# Deployment switches (config/scholarchain.conf, scholarchain.switches)
# ------------------------------------------------------------------------------------------------

variable "vector_backend" {
  description = "Vector backend switch (SCHOLARCHAIN_VECTOR_BACKEND). S3 Vectors is denied by an organization SCP for this account, so inprocess is final for the course; s3vectors creates the vector bucket and indexes."
  type        = string
  default     = "inprocess"

  validation {
    condition     = contains(["inprocess", "s3vectors"], var.vector_backend)
    error_message = "vector_backend must be inprocess or s3vectors."
  }
}

variable "llm_provider" {
  description = "Runtime LLM provider switch (SCHOLARCHAIN_LLM_PROVIDER)."
  type        = string
  default     = "anthropic"

  validation {
    condition     = contains(["anthropic", "bedrock"], var.llm_provider)
    error_message = "llm_provider must be anthropic or bedrock."
  }
}

variable "embedding_provider" {
  description = "Runtime query-embedding provider switch (SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER). bedrock is refused by the services at startup (the corpus vectors are voyage-4)."
  type        = string
  default     = "voyage"

  validation {
    condition     = contains(["voyage", "bedrock"], var.embedding_provider)
    error_message = "embedding_provider must be voyage or bedrock."
  }
}

variable "emr_mode" {
  description = "EMR mode switch (SCHOLARCHAIN_EMR_MODE). Resume 01 ruling R3: multi-node (1 primary + emr_core_instance_count core instances) within the account's 8 on-demand EC2 vCPU quota in us-east-2; single-node (one emr_single_node_instance_type) is the fallback."
  type        = string
  default     = "multi-node"

  validation {
    condition     = contains(["single-node", "multi-node", "serverless"], var.emr_mode)
    error_message = "emr_mode must be single-node, multi-node, or serverless."
  }
}

variable "budgets_enabled" {
  description = "Budgets switch (SCHOLARCHAIN_BUDGETS_ENABLED). When true, the AWS Budgets budget and its e-mail notifications are created (needs alert_email_addresses)."
  type        = bool
  default     = false
}

variable "graph_backend" {
  description = "Graph backend switch of the services (SCHOLARCHAIN_GRAPH_BACKEND). local loads the graph from files inside the container; neptune reads Neptune through IAM database authentication."
  type        = string
  default     = "neptune"

  validation {
    condition     = contains(["local", "neptune"], var.graph_backend)
    error_message = "graph_backend must be local or neptune."
  }
}

variable "stores" {
  description = "Store switch of the services (SCHOLARCHAIN_STORES): local files or aws (DynamoDB and S3)."
  type        = string
  default     = "aws"

  validation {
    condition     = contains(["local", "aws"], var.stores)
    error_message = "stores must be local or aws."
  }
}

variable "queue" {
  description = "Queue switch of the services (SCHOLARCHAIN_QUEUE): local in-process queue or sqs."
  type        = string
  default     = "sqs"

  validation {
    condition     = contains(["local", "sqs"], var.queue)
    error_message = "queue must be local or sqs."
  }
}

variable "bedrock_model_id" {
  description = "Bedrock foundation model ID (SCHOLARCHAIN_BEDROCK_MODEL_ID). Used only when llm_provider = bedrock, to scope bedrock:InvokeModel."
  type        = string
  default     = ""

  validation {
    condition     = var.bedrock_model_id == "" || can(regex("^[A-Za-z0-9._:-]{1,128}$", var.bedrock_model_id))
    error_message = "bedrock_model_id must be empty or a Bedrock model identifier."
  }

  validation {
    condition     = var.llm_provider != "bedrock" || var.bedrock_model_id != ""
    error_message = "bedrock_model_id must be set when llm_provider = bedrock (it scopes bedrock:InvokeModel)."
  }
}

# ------------------------------------------------------------------------------------------------
# Network
# ------------------------------------------------------------------------------------------------

variable "vpc_cidr" {
  description = "VPC CIDR block. Two public and two private /20 subnets are carved from it."
  type        = string
  default     = "10.40.0.0/16"

  validation {
    condition     = can(cidrnetmask(var.vpc_cidr)) && tonumber(split("/", var.vpc_cidr)[1]) <= 18
    error_message = "vpc_cidr must be an IPv4 CIDR block of /18 or larger."
  }
}

variable "allowed_ingress_cidrs" {
  description = "IPv4 CIDR blocks allowed to reach the ALB (HTTPS 443 and the HTTP 80 redirect). No default: the human sets it in the window's tfvars. 0.0.0.0/0 is refused."
  type        = list(string)

  validation {
    condition     = length(var.allowed_ingress_cidrs) > 0 && length(var.allowed_ingress_cidrs) <= 10
    error_message = "allowed_ingress_cidrs must list 1 to 10 CIDR blocks."
  }

  validation {
    condition     = alltrue([for c in var.allowed_ingress_cidrs : can(cidrnetmask(c)) && c != "0.0.0.0/0" && tonumber(split("/", c)[1]) >= 8])
    error_message = "Each allowed_ingress_cidrs entry must be an IPv4 CIDR block of /8 or smaller; 0.0.0.0/0 is refused."
  }
}

# ------------------------------------------------------------------------------------------------
# Service ports (config/scholarchain.conf, scholarchain.api.ports) and Fargate bounds
# ------------------------------------------------------------------------------------------------

variable "service_ports" {
  description = "Container ports (SCHOLARCHAIN_QUERY_API_PORT, SCHOLARCHAIN_EVIDENCE_GRAPH_API_PORT, SCHOLARCHAIN_JOB_WORKER_PORT); defaults equal config/scholarchain.conf."
  type = object({
    query_api          = number
    evidence_graph_api = number
    job_worker         = number
  })
  default = {
    query_api          = 8080
    evidence_graph_api = 8081
    job_worker         = 8082
  }

  validation {
    condition     = alltrue([for p in values(var.service_ports) : p >= 1024 && p <= 65535 && floor(p) == p]) && length(distinct(values(var.service_ports))) == 3
    error_message = "service_ports must be three different whole numbers in 1024..65535."
  }
}

variable "fargate_vcpu_quota" {
  description = "The account's on-demand Fargate vCPU quota in the Region (us-east-2: 4, checked by the human 2026-11-23). fargate_services is validated against it."
  type        = number
  default     = 4

  validation {
    condition     = var.fargate_vcpu_quota >= 1 && var.fargate_vcpu_quota <= 16 && floor(var.fargate_vcpu_quota) == var.fargate_vcpu_quota
    error_message = "fargate_vcpu_quota must be a whole number in 1..16."
  }
}

variable "fargate_services" {
  description = "Fargate task size and task-count bounds per service. cpu in CPU units (1024 = 1 vCPU), memory in MiB. Resume 01 ruling R2: query-api 0.5 vCPU x 1-2, evidence-graph-api 0.25 x 1-4, job-worker 0.25 x 1-2 (2.5 vCPU at maximum). Validated below against fargate_vcpu_quota, including a rolling deployment of any one service at its maximum."
  type = map(object({
    cpu       = number
    memory    = number
    min_tasks = number
    max_tasks = number
  }))
  default = {
    "query-api" = {
      cpu       = 512
      memory    = 2048
      min_tasks = 1
      max_tasks = 2
    }
    "evidence-graph-api" = {
      cpu       = 256
      memory    = 2048
      min_tasks = 1
      max_tasks = 4
    }
    "job-worker" = {
      cpu       = 256
      memory    = 2048
      min_tasks = 1
      max_tasks = 2
    }
  }

  validation {
    condition     = toset(keys(var.fargate_services)) == toset(["query-api", "evidence-graph-api", "job-worker"])
    error_message = "fargate_services must have exactly the keys query-api, evidence-graph-api, and job-worker."
  }

  # Valid Fargate CPU/memory pairs for the sizes allowed here (AWS documentation; assumption, verify
  # in the ECS task size table): 256 -> 512..2048; 512 -> 1024..4096; 1024 -> 2048..8192 (1 GiB steps).
  # Memory must also be >= 2048 MiB (the services need about -Xmx1536m, Phase 10 gate B7).
  validation {
    condition = alltrue([for s in values(var.fargate_services) :
      contains([256, 512, 1024], s.cpu) && s.memory >= 2048 && s.memory % 1024 == 0 && (
        (s.cpu == 256 && s.memory <= 2048) ||
        (s.cpu == 512 && s.memory <= 4096) ||
        (s.cpu == 1024 && s.memory <= 8192)
      )
    ])
    error_message = "Each service needs cpu 256, 512, or 1024 with a valid Fargate memory of at least 2048 MiB (256: 2048; 512: 2048-4096; 1024: 2048-8192, in 1024 MiB steps)."
  }

  validation {
    condition     = alltrue([for s in values(var.fargate_services) : s.min_tasks >= 1 && s.max_tasks >= s.min_tasks && s.max_tasks <= 4 && floor(s.min_tasks) == s.min_tasks && floor(s.max_tasks) == s.max_tasks])
    error_message = "Each service needs whole numbers 1 <= min_tasks <= max_tasks <= 4."
  }

  validation {
    condition     = sum([for s in values(var.fargate_services) : s.max_tasks * s.cpu]) <= var.fargate_vcpu_quota * 1024
    error_message = "The sum of max_tasks x cpu over the three services must not exceed fargate_vcpu_quota."
  }

  # Rolling deployment (compute module: minimum healthy 100 %, maximum 200 %): while one service
  # deploys at its maximum task count, ECS can run up to twice that service's tasks. The total of
  # all services at maximum plus the largest single service at maximum must stay within the quota
  # (defaults: 2.5 + 1.0 = 3.5 vCPU <= 4). Deploy one service at a time (scripts/deploy.sh).
  validation {
    condition = (
      sum([for s in values(var.fargate_services) : s.max_tasks * s.cpu]) +
      max([for s in values(var.fargate_services) : s.max_tasks * s.cpu]...)
    ) <= var.fargate_vcpu_quota * 1024
    error_message = "A rolling deployment of the largest service at its maximum (200 %) would exceed fargate_vcpu_quota: sum(max_tasks x cpu) + max(max_tasks x cpu) must be <= fargate_vcpu_quota x 1024."
  }

  # Repair 01 ruling R4: the one-off graph-loader task must also fit while it runs, even during a
  # rolling deployment at maximum (defaults: 2.5 + 1.0 + 0.25 = 3.75 vCPU <= 4).
  validation {
    condition = (
      sum([for s in values(var.fargate_services) : s.max_tasks * s.cpu]) +
      max([for s in values(var.fargate_services) : s.max_tasks * s.cpu]...) +
      var.graph_loader_cpu
    ) <= var.fargate_vcpu_quota * 1024
    error_message = "All services at maximum, a rolling deployment of the largest one, and the graph-loader task together must fit fargate_vcpu_quota: sum(max_tasks x cpu) + max(max_tasks x cpu) + graph_loader_cpu <= fargate_vcpu_quota x 1024."
  }
}

variable "graph_loader_image" {
  description = "Image of the one-off graph-loader task (repair 01 ruling R4): the public AWS CLI v2 image from public ECR, pinned to an exact version tag (never latest). The tag is an assumption until the window: verify it exists in the public ECR gallery (aws-cli/aws-cli) and that its CLI has the neptunedata commands."
  type        = string
  default     = "public.ecr.aws/aws-cli/aws-cli:2.22.0"

  validation {
    condition     = can(regex("^public\\.ecr\\.aws/aws-cli/aws-cli:2\\.[0-9]+\\.[0-9]+(@sha256:[0-9a-f]{64})?$", var.graph_loader_image))
    error_message = "graph_loader_image must be public.ecr.aws/aws-cli/aws-cli:2.X.Y (an exact AWS CLI v2 version, optionally with @sha256:<digest>)."
  }
}

variable "graph_loader_cpu" {
  description = "CPU units of the graph-loader task (256 = 0.25 vCPU, ruling R4)."
  type        = number
  default     = 256

  validation {
    condition     = var.graph_loader_cpu == 256
    error_message = "graph_loader_cpu must be 256 (0.25 vCPU, repair 01 ruling R4)."
  }
}

variable "graph_loader_memory" {
  description = "Memory (MiB) of the graph-loader task; a valid Fargate size for 0.25 vCPU."
  type        = number
  default     = 512

  validation {
    condition     = contains([512, 1024, 2048], var.graph_loader_memory)
    error_message = "graph_loader_memory must be 512, 1024, or 2048 MiB (valid Fargate sizes for 0.25 vCPU)."
  }
}

variable "scale_out_cooldown_seconds" {
  description = "Target-tracking scale-out cooldown (used in step 2)."
  type        = number
  default     = 60

  validation {
    condition     = var.scale_out_cooldown_seconds >= 30 && var.scale_out_cooldown_seconds <= 600
    error_message = "scale_out_cooldown_seconds must be in 30..600."
  }
}

variable "scale_in_cooldown_seconds" {
  description = "Target-tracking scale-in cooldown (used in step 2); short enough that scale-in is observable within the window."
  type        = number
  default     = 120

  validation {
    condition     = var.scale_in_cooldown_seconds >= 60 && var.scale_in_cooldown_seconds <= 900
    error_message = "scale_in_cooldown_seconds must be in 60..900."
  }
}

variable "log_retention_days" {
  description = "CloudWatch Logs retention for the service log groups (created in step 2)."
  type        = number
  default     = 7

  validation {
    condition     = contains([1, 3, 5, 7, 14], var.log_retention_days)
    error_message = "log_retention_days must be one of 1, 3, 5, 7, 14."
  }
}

# ------------------------------------------------------------------------------------------------
# Job queue (config/scholarchain.conf, scholarchain.jobs)
# ------------------------------------------------------------------------------------------------

variable "jobs_visibility_timeout_seconds" {
  description = "SQS visibility timeout and SCHOLARCHAIN_JOBS_VISIBILITY_TIMEOUT_SECONDS; config default 300 (>= llm.requestTimeoutMs x llm.maxCallsPerQuery = 240 s)."
  type        = number
  default     = 300

  validation {
    condition     = var.jobs_visibility_timeout_seconds >= 240 && var.jobs_visibility_timeout_seconds <= 43200
    error_message = "jobs_visibility_timeout_seconds must be in 240..43200."
  }
}

variable "jobs_max_receives" {
  description = "SQS redrive maxReceiveCount and SCHOLARCHAIN_JOBS_MAX_RECEIVES (the SQS adapter refuses to start unless they are equal); config default 3."
  type        = number
  default     = 3

  validation {
    condition     = var.jobs_max_receives >= 1 && var.jobs_max_receives <= 1000
    error_message = "jobs_max_receives must be in 1..1000."
  }
}

variable "jobs_receive_wait_seconds" {
  description = "SQS long-poll wait: the queue's ReceiveMessageWaitTimeSeconds and SCHOLARCHAIN_JOBS_RECEIVE_WAIT_SECONDS for the job-worker (human addendum 2026-11-23: 20 s)."
  type        = number
  default     = 20

  validation {
    condition     = var.jobs_receive_wait_seconds >= 0 && var.jobs_receive_wait_seconds <= 20
    error_message = "jobs_receive_wait_seconds must be in 0..20."
  }
}

# ------------------------------------------------------------------------------------------------
# Neptune
# ------------------------------------------------------------------------------------------------

variable "neptune_engine_version" {
  description = "Pinned Neptune engine version. Checked at plan time by data.aws_neptune_engine_version."
  type        = string
  default     = "1.4.5.0"

  validation {
    condition     = can(regex("^1\\.[0-9]+\\.[0-9]+\\.[0-9]+$", var.neptune_engine_version))
    error_message = "neptune_engine_version must look like 1.x.y.z."
  }
}

variable "neptune_preferred_instance_classes" {
  description = "Instance classes in order of preference; the first one orderable for the pinned engine version in this Region is used (data.aws_neptune_orderable_db_instance). Allowed: the smallest burstable classes db.t4g.medium and db.t3.medium (default), and db.r6g.large as load-time sizing for the bounded course window only (Phase 14 window repair 04 R1: bulk loads hit OUT_OF_MEMORY_ERROR on db.t4g.medium; about $0.35/hour versus about $0.09; the instance class changes in place, and teardown follows the window)."
  type        = list(string)
  default     = ["db.t4g.medium", "db.t3.medium"]

  validation {
    condition     = length(var.neptune_preferred_instance_classes) > 0 && alltrue([for c in var.neptune_preferred_instance_classes : contains(["db.t4g.medium", "db.t3.medium", "db.r6g.large"], c)])
    error_message = "neptune_preferred_instance_classes may contain only db.t4g.medium, db.t3.medium, and db.r6g.large (bounded capacity; db.r6g.large is load-time sizing for the course window only)."
  }
}

variable "neptune_port" {
  description = "Neptune port; equals scholarchain.storage.neptune.port (8182)."
  type        = number
  default     = 8182

  validation {
    condition     = var.neptune_port >= 1150 && var.neptune_port <= 65535
    error_message = "neptune_port must be in 1150..65535."
  }
}

variable "neptune_query_timeout_ms" {
  description = "Neptune server-side query timeout (DB parameter neptune_query_timeout), ms. Bounds runaway queries; above the 5 s client template timeout."
  type        = number
  default     = 20000

  validation {
    condition     = var.neptune_query_timeout_ms >= 10000 && var.neptune_query_timeout_ms <= 120000
    error_message = "neptune_query_timeout_ms must be in 10000..120000."
  }
}

variable "neptune_load_prefix" {
  description = "Key prefix (in the data bucket) of the Neptune bulk-load files; the loader role reads only this prefix."
  type        = string
  default     = "neptune-load/"

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9/_.-]*/$", var.neptune_load_prefix))
    error_message = "neptune_load_prefix must be a relative key prefix ending in '/'."
  }
}

# ------------------------------------------------------------------------------------------------
# EMR (transient clusters are created by scripts/run-bounded-pipeline.sh, not by Terraform)
# ------------------------------------------------------------------------------------------------

# Amendment 8 (docs/agents.md decision 22): two EMR releases. These two variables are the only
# place in infra/ and scripts/ that names a release label; scripts/run-bounded-pipeline.sh reads
# them from the `emr` output. Changing either needs a ratified amendment.

variable "hadoop_release_label" {
  description = "EMR release label of the transient Hadoop MapReduce cluster (Applications=Hadoop); the Hadoop pin of docs/agents.md decision 22 (amendment 8)."
  type        = string
  default     = "emr-7.14.0"

  validation {
    condition     = var.hadoop_release_label == "emr-7.14.0"
    error_message = "hadoop_release_label must be the Hadoop target release of docs/agents.md decision 22 (amendment 8); changing it needs a ratified amendment."
  }
}

variable "spark_release_label" {
  description = "EMR release label of the transient Spark cluster (Applications=Spark); the Spark pin of docs/agents.md decision 22 (amendment 8)."
  type        = string
  default     = "emr-spark-8.1.0"

  validation {
    condition     = var.spark_release_label == "emr-spark-8.1.0"
    error_message = "spark_release_label must be the Spark target release of docs/agents.md decision 22 (amendment 8); changing it needs a ratified amendment."
  }
}

# EMR cluster shape (resume 01 ruling R3). On-demand only. The allowed types and their vCPU counts
# are listed in each validation below (2-vCPU large and 4-vCPU xlarge general-purpose types).

variable "ec2_vcpu_quota" {
  description = "The account's on-demand standard EC2 vCPU quota in the Region (us-east-2: 8, checked by the human 2026-11-23). The selected EMR shape is validated against it."
  type        = number
  default     = 8

  validation {
    condition     = var.ec2_vcpu_quota >= 2 && var.ec2_vcpu_quota <= 64 && floor(var.ec2_vcpu_quota) == var.ec2_vcpu_quota
    error_message = "ec2_vcpu_quota must be a whole number in 2..64."
  }
}

variable "emr_primary_instance_type" {
  description = "multi-node: instance type of the primary node (default m5.large, 2 vCPU, on-demand)."
  type        = string
  default     = "m5.large"

  validation {
    condition     = contains(["m5.large", "m6i.large", "m7i.large", "m5.xlarge", "m6i.xlarge", "m7i.xlarge"], var.emr_primary_instance_type)
    error_message = "emr_primary_instance_type must be one of m5.large, m6i.large, m7i.large, m5.xlarge, m6i.xlarge, m7i.xlarge."
  }
}

variable "emr_core_instance_type" {
  description = "multi-node: instance type of the core nodes (default m5.large, 2 vCPU, on-demand)."
  type        = string
  default     = "m5.large"

  validation {
    condition     = contains(["m5.large", "m6i.large", "m7i.large", "m5.xlarge", "m6i.xlarge", "m7i.xlarge"], var.emr_core_instance_type)
    error_message = "emr_core_instance_type must be one of m5.large, m6i.large, m7i.large, m5.xlarge, m6i.xlarge, m7i.xlarge."
  }
}

variable "emr_single_node_instance_type" {
  description = "single-node fallback: instance type of the only node (default m5.xlarge, 4 vCPU, on-demand)."
  type        = string
  default     = "m5.xlarge"

  validation {
    condition     = contains(["m5.large", "m6i.large", "m7i.large", "m5.xlarge", "m6i.xlarge", "m7i.xlarge"], var.emr_single_node_instance_type)
    error_message = "emr_single_node_instance_type must be one of m5.large, m6i.large, m7i.large, m5.xlarge, m6i.xlarge, m7i.xlarge."
  }
}

variable "emr_core_instance_count" {
  description = "multi-node: number of core instances (default 2: 1 primary + 2 core m5.large = 6 vCPU, 2 vCPU headroom in the 8 vCPU quota). The selected shape is validated against ec2_vcpu_quota."
  type        = number
  default     = 2

  validation {
    condition     = var.emr_core_instance_count >= 1 && var.emr_core_instance_count <= 3 && floor(var.emr_core_instance_count) == var.emr_core_instance_count
    error_message = "emr_core_instance_count must be a whole number in 1..3."
  }

  validation {
    condition = (
      var.emr_mode != "multi-node" ||
      lookup({ "m5.large" = 2, "m6i.large" = 2, "m7i.large" = 2, "m5.xlarge" = 4, "m6i.xlarge" = 4, "m7i.xlarge" = 4 }, var.emr_primary_instance_type, 99) +
      var.emr_core_instance_count * lookup({ "m5.large" = 2, "m6i.large" = 2, "m7i.large" = 2, "m5.xlarge" = 4, "m6i.xlarge" = 4, "m7i.xlarge" = 4 }, var.emr_core_instance_type, 99)
      <= var.ec2_vcpu_quota
      ) && (
      var.emr_mode != "single-node" ||
      lookup({ "m5.large" = 2, "m6i.large" = 2, "m7i.large" = 2, "m5.xlarge" = 4, "m6i.xlarge" = 4, "m7i.xlarge" = 4 }, var.emr_single_node_instance_type, 99) <= var.ec2_vcpu_quota
    )
    error_message = "The selected EMR shape exceeds ec2_vcpu_quota (multi-node: primary vCPU + core count x core vCPU; single-node: the node's vCPU)."
  }
}

variable "emr_idle_timeout_seconds" {
  description = "Idle-timeout auto-termination for transient clusters (passed to the pipeline script)."
  type        = number
  default     = 1800

  validation {
    condition     = var.emr_idle_timeout_seconds >= 60 && var.emr_idle_timeout_seconds <= 7200
    error_message = "emr_idle_timeout_seconds must be in 60..7200."
  }
}

variable "emr_log_prefix" {
  description = "Key prefix of EMR logs in the logs bucket."
  type        = string
  default     = "emr-logs/"

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9/_.-]*/$", var.emr_log_prefix))
    error_message = "emr_log_prefix must be a relative key prefix ending in '/'."
  }
}

# ------------------------------------------------------------------------------------------------
# Stateful safety
# ------------------------------------------------------------------------------------------------

variable "cleanup_mode" {
  description = "false (default, persistent-environment safety): deletion protection on, final Neptune snapshot taken, ECR repositories with images not deletable. true (course window): the environment can be removed by scripts/cleanup.sh. Explicit overrides below win when set."
  type        = bool
  default     = false
}

variable "deletion_protection" {
  description = "Override of deletion protection for Neptune and DynamoDB; null derives it from cleanup_mode (protected unless cleanup_mode)."
  type        = bool
  default     = null
}

variable "neptune_skip_final_snapshot" {
  description = "Override of the Neptune final snapshot; null derives it from cleanup_mode (snapshot taken unless cleanup_mode)."
  type        = bool
  default     = null
}

variable "neptune_backup_retention_days" {
  description = "Neptune automated backup retention, days."
  type        = number
  default     = 1

  validation {
    condition     = var.neptune_backup_retention_days >= 1 && var.neptune_backup_retention_days <= 35
    error_message = "neptune_backup_retention_days must be in 1..35."
  }
}

# ------------------------------------------------------------------------------------------------
# Secrets: SSM Parameter Store SecureString NAMES only. The human creates the parameters in the
# window; no value ever appears in this configuration, tfvars, state, or plan output.
# ------------------------------------------------------------------------------------------------

variable "ssm_parameter_names" {
  description = "Names of the SecureString parameters injected into the tasks: Anthropic key (SCHOLARCHAIN_ANTHROPIC_API_KEY), Voyage key (SCHOLARCHAIN_VOYAGE_API_KEY), API bearer token (SCHOLARCHAIN_API_TOKEN). They must use the AWS-managed aws/ssm key."
  type = object({
    anthropic_api_key = string
    voyage_api_key    = string
    api_token         = string
  })
  default = {
    anthropic_api_key = "/scholarchain/course/anthropic-api-key"
    voyage_api_key    = "/scholarchain/course/voyage-api-key"
    api_token         = "/scholarchain/course/api-token"
  }

  validation {
    condition     = alltrue([for n in values(var.ssm_parameter_names) : can(regex("^/[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*$", n))]) && length(distinct(values(var.ssm_parameter_names))) == 3
    error_message = "ssm_parameter_names must be three different absolute parameter names such as /scholarchain/course/api-token."
  }
}

# ------------------------------------------------------------------------------------------------
# Service images and runtime settings (step 2)
# ------------------------------------------------------------------------------------------------

variable "image_tags" {
  description = "Image tag per service: the Git commit SHA that scripts/package.sh tags and pushes (ECR tags are immutable). A 40-zero placeholder is valid for plan only."
  type        = map(string)

  validation {
    condition     = toset(keys(var.image_tags)) == toset(["query-api", "evidence-graph-api", "job-worker"])
    error_message = "image_tags must have exactly the keys query-api, evidence-graph-api, and job-worker."
  }

  validation {
    condition     = alltrue([for t in values(var.image_tags) : can(regex("^[0-9a-f]{7,40}$", t))])
    error_message = "Each image tag must be a lower-case hexadecimal Git commit SHA (7 to 40 characters); mutable tags such as latest are refused."
  }
}

variable "llm_model_id" {
  description = "Runtime LLM model ID (SCHOLARCHAIN_LLM_MODEL_ID; no config default). Default: the model of the Phase 9 and 10 live runs."
  type        = string
  default     = "claude-haiku-5-5"

  validation {
    condition     = can(regex("^[A-Za-z0-9._:-]{1,128}$", var.llm_model_id)) && !startswith(var.llm_model_id, "PLACEHOLDER")
    error_message = "llm_model_id must be a model identifier (not a PLACEHOLDER_* value)."
  }
}

variable "embedding_model_id" {
  description = "Paid-call confirmation SCHOLARCHAIN_EMBEDDING_MODEL_ID; must equal scholarchain.embedding.model in config/scholarchain.conf (voyage-4)."
  type        = string
  default     = "voyage-4"

  validation {
    condition     = can(regex("^[A-Za-z0-9._:-]{1,64}$", var.embedding_model_id)) && !startswith(var.embedding_model_id, "PLACEHOLDER")
    error_message = "embedding_model_id must be a model identifier (not a PLACEHOLDER_* value)."
  }
}

variable "vector_subset_s3_key" {
  description = "RAG-bucket key of vector-subset-manifest.json (SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY; served with SCHOLARCHAIN_VECTOR_SUBSET_SOURCE=s3). No default: the human uploads the snapshot in the window."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9/=._-]*vector-subset-manifest\\.json$", var.vector_subset_s3_key)) && !strcontains(var.vector_subset_s3_key, "..")
    error_message = "vector_subset_s3_key must be a relative S3 key ending in vector-subset-manifest.json."
  }
}

variable "llm_task_caps" {
  description = "LLM run caps passed to each query-api and job-worker task (--cap-dollars, --cap-calls; they can only lower llm.runCaps, $1.00 and 200 calls). Each task process has its own caps, so the worst case is caps x (max query-api tasks + max job-worker tasks)."
  type = object({
    cap_dollars = number
    cap_calls   = number
  })
  default = {
    cap_dollars = 0.25
    cap_calls   = 50
  }

  validation {
    condition     = var.llm_task_caps.cap_dollars > 0 && var.llm_task_caps.cap_dollars <= 1 && var.llm_task_caps.cap_calls >= 1 && var.llm_task_caps.cap_calls <= 200 && floor(var.llm_task_caps.cap_calls) == var.llm_task_caps.cap_calls
    error_message = "llm_task_caps needs 0 < cap_dollars <= 1.00 and a whole cap_calls in 1..200 (within llm.runCaps)."
  }
}

variable "evidence_graph_api_rate_limit_per_minute" {
  description = "evidence-graph-api only: per-token request rate limit per minute, passed as SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE (the environment override of api.rateLimit.requestsPerMinutePerToken in config/scholarchain.conf; range 1..100000). Course default 6000 for the load test (Phase 14 pre-flight ruling R2). query-api gets no override and keeps the config default; its LLM budget is unchanged. The limiter is per task process."
  type        = number
  default     = 6000

  validation {
    condition     = var.evidence_graph_api_rate_limit_per_minute >= 1 && var.evidence_graph_api_rate_limit_per_minute <= 100000 && floor(var.evidence_graph_api_rate_limit_per_minute) == var.evidence_graph_api_rate_limit_per_minute
    error_message = "evidence_graph_api_rate_limit_per_minute must be a whole number in 1..100000 (the config range of api.rateLimit.requestsPerMinutePerToken)."
  }
}

# Phase 14 timeout prep (repair01-R4 report): graph read timeouts, the synchronous query deadline and
# the request pool size, as task environment overrides of config/scholarchain.conf. Every default
# equals the config file value, so an unchanged course.tfvars keeps today's runtime behaviour. All
# three services get all four values (the startup cross-checks run in every service). Window-2
# suggestion: retrieval_graph_timeout_ms = 12000, neptune_client_query_timeout_ms = 12000,
# api_synchronous_deadline_ms = 25000. (neptune_query_timeout_ms above is a different value: the
# Neptune server-side DB parameter.)

variable "retrieval_graph_timeout_ms" {
  description = "Outer per-read graph limit, ms: SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS (retrieval.graphTimeoutMs, GuardedGraphStore wait per graph call). Config default 5000. Must not exceed neptune_client_query_timeout_ms or api_synchronous_deadline_ms (the services refuse to start otherwise)."
  type        = number
  default     = 5000

  validation {
    condition     = var.retrieval_graph_timeout_ms >= 1000 && var.retrieval_graph_timeout_ms <= 30000 && floor(var.retrieval_graph_timeout_ms) == var.retrieval_graph_timeout_ms
    error_message = "retrieval_graph_timeout_ms must be a whole number in 1000..30000."
  }

  validation {
    condition     = var.retrieval_graph_timeout_ms <= var.neptune_client_query_timeout_ms && var.retrieval_graph_timeout_ms <= var.api_synchronous_deadline_ms
    error_message = "retrieval_graph_timeout_ms must not exceed neptune_client_query_timeout_ms or api_synchronous_deadline_ms (ConfigLoader startup cross-checks). Raise the inner timeout and the deadline together with it."
  }
}

variable "neptune_client_query_timeout_ms" {
  description = "Inner per-read graph limit, ms: SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS (storage.neptune.queryTimeoutMs, Neptune client timeout per openCypher or Gremlin call; the T5 shortest-path search runs all its depths inside one such budget). Config default 5000. Not the server-side DB parameter neptune_query_timeout_ms; kept at or below it and at or below api_synchronous_deadline_ms."
  type        = number
  default     = 5000

  validation {
    condition     = var.neptune_client_query_timeout_ms >= 1000 && var.neptune_client_query_timeout_ms <= 30000 && floor(var.neptune_client_query_timeout_ms) == var.neptune_client_query_timeout_ms
    error_message = "neptune_client_query_timeout_ms must be a whole number in 1000..30000."
  }

  validation {
    condition     = var.neptune_client_query_timeout_ms <= var.api_synchronous_deadline_ms && var.neptune_client_query_timeout_ms <= var.neptune_query_timeout_ms
    error_message = "neptune_client_query_timeout_ms must not exceed api_synchronous_deadline_ms or the server-side neptune_query_timeout_ms (the server would end the query first)."
  }
}

variable "api_synchronous_deadline_ms" {
  description = "Synchronous POST /v1/query deadline, ms: SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS (api.synchronousDeadlineMs). A query not finished by then is handed to a job and answered 202; there is no separate async threshold. Config default 15000. Must stay below the ALB idle timeout, or the load balancer may close sync requests before the 202 handoff."
  type        = number
  default     = 15000

  validation {
    condition     = var.api_synchronous_deadline_ms >= 5000 && var.api_synchronous_deadline_ms <= 50000 && floor(var.api_synchronous_deadline_ms) == var.api_synchronous_deadline_ms
    error_message = "api_synchronous_deadline_ms must be a whole number in 5000..50000."
  }

  validation {
    condition     = var.api_synchronous_deadline_ms < var.alb_idle_timeout_seconds * 1000
    error_message = "api_synchronous_deadline_ms must be below alb_idle_timeout_seconds x 1000."
  }
}

variable "api_max_threads" {
  description = "Graph pool size: SCHOLARCHAIN_API_MAX_THREADS (api.threadPool.maxThreads). Config default 16. There is no graph-only key: the same value also sizes the store, vector, workflow and HTTP request pools in every service. The queue length (api.threadPool.maxQueuedRequests, 64) is not changed."
  type        = number
  default     = 16

  validation {
    condition     = var.api_max_threads >= 4 && var.api_max_threads <= 64 && floor(var.api_max_threads) == var.api_max_threads
    error_message = "api_max_threads must be a whole number in 4..64."
  }
}

variable "jvm_max_ram_percent" {
  description = "JVM heap as a percentage of the task memory (JAVA_TOOL_OPTIONS -XX:MaxRAMPercentage). 75 % of 2048 MiB = 1536 MiB, the heap the Phase 10 smoke needed."
  type        = number
  default     = 75

  validation {
    condition     = var.jvm_max_ram_percent >= 50 && var.jvm_max_ram_percent <= 85
    error_message = "jvm_max_ram_percent must be in 50..85 (headroom for metaspace, threads, and direct buffers)."
  }
}

variable "readonly_root_filesystem" {
  description = "Run the service containers with a read-only root file system (/tmp is a writable task volume; SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT lives under it)."
  type        = bool
  default     = true
}

variable "health_check_grace_period_seconds" {
  description = "Grace period before ALB health checks count against a new API task (the vector subset and texts load at start)."
  type        = number
  default     = 180

  validation {
    condition     = var.health_check_grace_period_seconds >= 30 && var.health_check_grace_period_seconds <= 600
    error_message = "health_check_grace_period_seconds must be in 30..600."
  }
}

variable "cpu_target_percent" {
  description = "Target-tracking ECS average CPU utilization for every service, percent."
  type        = number
  default     = 60

  validation {
    condition     = var.cpu_target_percent >= 20 && var.cpu_target_percent <= 90
    error_message = "cpu_target_percent must be in 20..90."
  }
}

variable "request_count_targets" {
  description = "Target-tracking ALB requests per target per minute for the two API services. query-api requests may call the LLM, so its target is low; evidence-graph-api is the elasticity subject."
  type        = map(number)
  default = {
    "query-api"          = 30
    "evidence-graph-api" = 300
  }

  validation {
    condition     = toset(keys(var.request_count_targets)) == toset(["query-api", "evidence-graph-api"]) && alltrue([for v in values(var.request_count_targets) : v >= 1 && v <= 100000])
    error_message = "request_count_targets must have exactly query-api and evidence-graph-api, each in 1..100000."
  }
}

# ------------------------------------------------------------------------------------------------
# Ingress (ALB)
# ------------------------------------------------------------------------------------------------

variable "alb_idle_timeout_seconds" {
  description = "ALB idle timeout; must stay above api_synchronous_deadline_ms (default 15 s; validated there)."
  type        = number
  default     = 60

  validation {
    condition     = var.alb_idle_timeout_seconds >= 20 && var.alb_idle_timeout_seconds <= 300
    error_message = "alb_idle_timeout_seconds must be in 20..300."
  }
}

variable "alb_ssl_policy" {
  description = "HTTPS listener security policy (TLS 1.2 and 1.3 only)."
  type        = string
  default     = "ELBSecurityPolicy-TLS13-1-2-2021-06"

  validation {
    condition     = contains(["ELBSecurityPolicy-TLS13-1-2-2021-06", "ELBSecurityPolicy-TLS13-1-2-Res-2021-06", "ELBSecurityPolicy-TLS13-1-3-2021-06"], var.alb_ssl_policy)
    error_message = "alb_ssl_policy must be a TLS 1.2+/1.3 ELB security policy."
  }
}

variable "self_signed_cert_validity_hours" {
  description = "Validity of the self-signed ALB certificate, hours (the window is about 24 hours)."
  type        = number
  default     = 720

  validation {
    condition     = var.self_signed_cert_validity_hours >= 48 && var.self_signed_cert_validity_hours <= 2160
    error_message = "self_signed_cert_validity_hours must be in 48..2160."
  }
}

variable "target_health_check" {
  description = "ALB target health check (GET /readyz, 200 only)."
  type = object({
    path                = string
    interval_seconds    = number
    timeout_seconds     = number
    healthy_threshold   = number
    unhealthy_threshold = number
  })
  default = {
    path                = "/readyz"
    interval_seconds    = 15
    timeout_seconds     = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  validation {
    condition     = var.target_health_check.path == "/readyz" && var.target_health_check.timeout_seconds < var.target_health_check.interval_seconds
    error_message = "target_health_check.path must be /readyz and timeout_seconds below interval_seconds."
  }
}

variable "deregistration_delay_seconds" {
  description = "ALB target deregistration delay; short so scale-in is observable within the window."
  type        = number
  default     = 30

  validation {
    condition     = var.deregistration_delay_seconds >= 0 && var.deregistration_delay_seconds <= 300
    error_message = "deregistration_delay_seconds must be in 0..300."
  }
}

variable "service_selector_header" {
  description = "Header that routes /healthz, /readyz and /metrics to evidence-graph-api through the ALB (value evidence-graph-api); without it they reach query-api."
  type        = string
  default     = "X-ScholarChain-Service"

  validation {
    condition     = can(regex("^[A-Za-z0-9-]{1,40}$", var.service_selector_header))
    error_message = "service_selector_header must be an HTTP header name."
  }
}

# ------------------------------------------------------------------------------------------------
# Observability, alarms, budget
# ------------------------------------------------------------------------------------------------

variable "alarm_5xx_rate_percent" {
  description = "ALB 5xx rate alarm threshold, percent of requests."
  type        = number
  default     = 5

  validation {
    condition     = var.alarm_5xx_rate_percent > 0 && var.alarm_5xx_rate_percent <= 100
    error_message = "alarm_5xx_rate_percent must be in (0, 100]."
  }
}

variable "alarm_5xx_min_requests" {
  description = "Requests per minute below which the 5xx rate alarm treats the minute as healthy."
  type        = number
  default     = 5

  validation {
    condition     = var.alarm_5xx_min_requests >= 1
    error_message = "alarm_5xx_min_requests must be at least 1."
  }
}

variable "alert_email_addresses" {
  description = "E-mail addresses for alarm and budget notifications. Set only in the gitignored course.tfvars, never in the example. Each address must confirm the SNS subscription."
  type        = list(string)
  default     = []

  validation {
    condition     = length(var.alert_email_addresses) <= 5 && alltrue([for e in var.alert_email_addresses : can(regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", e))])
    error_message = "alert_email_addresses must list at most 5 e-mail addresses."
  }

  validation {
    condition     = !var.budgets_enabled || length(var.alert_email_addresses) > 0
    error_message = "budgets_enabled = true needs at least one alert_email_addresses entry (budget notifications need a subscriber)."
  }
}

variable "budget_limit_usd" {
  description = "Monthly cost budget limit, USD (created only when budgets_enabled)."
  type        = number
  default     = 20

  validation {
    condition     = var.budget_limit_usd > 0 && var.budget_limit_usd <= 100
    error_message = "budget_limit_usd must be in (0, 100]."
  }
}

variable "budget_alert_thresholds_usd" {
  description = "Actual-spend budget notification thresholds, USD."
  type        = list(number)
  default     = [10, 15, 20]

  validation {
    condition     = length(var.budget_alert_thresholds_usd) >= 1 && length(var.budget_alert_thresholds_usd) <= 5 && alltrue([for t in var.budget_alert_thresholds_usd : t > 0 && t <= var.budget_limit_usd])
    error_message = "budget_alert_thresholds_usd must list 1 to 5 amounts in (0, budget_limit_usd]."
  }
}

variable "emr_require_imdsv2" {
  description = "Require IMDSv2 on transient EMR instances (EMR security configuration)."
  type        = bool
  default     = true
}
