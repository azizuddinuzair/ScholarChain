output "vpc_id" {
  description = "VPC ID."
  value       = aws_vpc.this.id
}

output "public_subnet_ids" {
  description = "Public subnet IDs (ALB, ECS tasks, transient EMR nodes)."
  value       = aws_subnet.public[*].id
}

output "private_subnet_ids" {
  description = "Private subnet IDs (Neptune)."
  value       = aws_subnet.private[*].id
}

output "alb_security_group_id" {
  description = "ALB security group ID."
  value       = aws_security_group.alb.id
}

output "service_security_group_ids" {
  description = "Security group ID per service."
  value       = { for k, sg in aws_security_group.service : k => sg.id }
}

output "neptune_security_group_id" {
  description = "Neptune security group ID."
  value       = aws_security_group.neptune.id
}

output "graph_loader_security_group_id" {
  description = "Security group ID of the one-off graph-loader task."
  value       = aws_security_group.graph_loader.id
}

output "emr_primary_security_group_id" {
  description = "EMR-managed primary security group ID."
  value       = aws_security_group.emr["primary"].id
}

output "emr_core_security_group_id" {
  description = "EMR-managed core security group ID."
  value       = aws_security_group.emr["core"].id
}

output "s3_gateway_endpoint_id" {
  description = "S3 gateway endpoint ID."
  value       = aws_vpc_endpoint.s3.id
}

output "dynamodb_gateway_endpoint_id" {
  description = "DynamoDB gateway endpoint ID."
  value       = aws_vpc_endpoint.dynamodb.id
}

output "availability_zones" {
  description = "Availability Zone names of the subnets (from the zone-ID allowlist)."
  value       = local.azs
}

output "flow_log_id" {
  description = "VPC flow log ID."
  value       = aws_flow_log.vpc.id
}
