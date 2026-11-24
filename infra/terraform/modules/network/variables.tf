variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "vpc_cidr" {
  description = "VPC CIDR block (/18 or larger)."
  type        = string
}

variable "allowed_ingress_cidrs" {
  description = "IPv4 CIDR blocks allowed to reach the ALB on 443 and 80."
  type        = list(string)
}

variable "service_ports" {
  description = "Container ports of query-api, evidence-graph-api, and job-worker."
  type = object({
    query_api          = number
    evidence_graph_api = number
    job_worker         = number
  })
}

variable "neptune_port" {
  description = "Neptune port."
  type        = number
}

variable "availability_zone_ids" {
  description = "The two Availability Zone IDs (allowlist) of the subnets."
  type        = list(string)
}

variable "flow_log_bucket_arn" {
  description = "ARN of the logs bucket that receives VPC flow logs (its policy grants delivery.logs.amazonaws.com)."
  type        = string
}

variable "flow_log_prefix" {
  description = "Key prefix of the VPC flow logs in the logs bucket (no trailing slash)."
  type        = string
}
