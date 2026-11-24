variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "vpc_id" {
  description = "VPC ID."
  type        = string
}

variable "subnet_ids" {
  description = "Public subnet IDs of the internet-facing ALB (two Availability Zones)."
  type        = list(string)
}

variable "alb_security_group_id" {
  description = "ALB security group (ingress from allowed_ingress_cidrs only; network module)."
  type        = string
}

variable "api_ports" {
  description = "Container port per API service (query-api, evidence-graph-api)."
  type        = map(number)
}

variable "deletion_protection" {
  description = "ALB deletion protection (derived from cleanup_mode)."
  type        = bool
}

variable "access_logs_bucket" {
  description = "Logs bucket name for ALB access logs (its policy grants the ELB log delivery)."
  type        = string
}

variable "access_logs_prefix" {
  description = "Key prefix of the ALB access logs (no trailing slash)."
  type        = string
}

variable "idle_timeout_seconds" {
  description = "ALB idle timeout; above the 15 s synchronous query deadline."
  type        = number
}

variable "ssl_policy" {
  description = "HTTPS listener security policy (TLS 1.2 and 1.3 only)."
  type        = string
}

variable "certificate_validity_hours" {
  description = "Validity of the self-signed certificate, hours."
  type        = number
}

variable "health_check" {
  description = "Target group health check settings (path /readyz)."
  type = object({
    path                = string
    interval_seconds    = number
    timeout_seconds     = number
    healthy_threshold   = number
    unhealthy_threshold = number
  })
}

variable "deregistration_delay_seconds" {
  description = "Target deregistration delay; short so scale-in is observable within the window."
  type        = number
}

variable "service_selector_header" {
  description = "Request header that routes /healthz, /readyz, and /metrics to evidence-graph-api (otherwise they go to query-api)."
  type        = string
}
