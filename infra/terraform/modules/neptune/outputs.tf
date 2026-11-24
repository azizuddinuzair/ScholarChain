output "cluster_identifier" {
  description = "Neptune cluster identifier."
  value       = aws_neptune_cluster.this.cluster_identifier
}

output "cluster_resource_id" {
  description = "Neptune cluster resource ID (scopes neptune-db IAM actions)."
  value       = aws_neptune_cluster.this.cluster_resource_id
}

output "endpoint" {
  description = "Writer endpoint host name (SCHOLARCHAIN_NEPTUNE_ENDPOINT: host only, no scheme or port)."
  value       = aws_neptune_cluster.this.endpoint
}

output "reader_endpoint" {
  description = "Reader endpoint host name."
  value       = aws_neptune_cluster.this.reader_endpoint
}

output "port" {
  description = "Neptune port."
  value       = aws_neptune_cluster.this.port
}

output "instance_class" {
  description = "Instance class chosen from the preference list."
  value       = aws_neptune_cluster_instance.this.instance_class
}
