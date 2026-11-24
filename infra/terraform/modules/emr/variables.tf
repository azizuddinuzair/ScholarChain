variable "name_prefix" {
  description = "Resource name prefix (<project>-<environment>)."
  type        = string
}

variable "require_imdsv2" {
  description = "Require IMDSv2 (hop limit 1) on EMR instances through the security configuration."
  type        = bool
}
