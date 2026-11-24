output "security_configuration_name" {
  description = "EMR security configuration name (passed to create-cluster by the pipeline script)."
  value       = aws_emr_security_configuration.this.name
}
