# Network: one VPC across two Availability Zones, NO NAT gateway.
#
# - Public subnets (one per AZ): ECS tasks with public IPs (to reach ECR, CloudWatch Logs, SQS, SSM,
#   and the LLM and embedding APIs without a NAT gateway), the ALB, and the transient EMR node.
#   Inbound traffic to tasks is accepted only from the ALB security group (the one-off graph-loader
#   task accepts none); EMR security groups
#   receive only the rules EMR itself manages.
# - Private subnets (one per AZ): Neptune only. No route to the internet.
# - S3 and DynamoDB gateway endpoints on every route table (free; keeps S3 and DynamoDB traffic on
#   the AWS network).
# - VPC flow logs (all traffic, 10-minute aggregation) to the logs bucket under flow_log_prefix
#   (S3 delivery: no IAM role, no CloudWatch Logs ingestion; objects expire with the logs bucket).

# The zone IDs are an allowlist (zone-id filter), so the AZ set is closed and never grows when AWS
# adds a zone; the plan fails if a listed zone is not available.
data "aws_availability_zones" "available" {
  state = "available"

  filter {
    name   = "zone-id"
    values = var.availability_zone_ids
  }
}

data "aws_region" "current" {}

locals {
  azs = data.aws_availability_zones.available.names

  # /20 subnets: public 0 and 1, private 8 and 9 (room left for growth).
  public_cidrs  = [for i in range(2) : cidrsubnet(var.vpc_cidr, 4, i)]
  private_cidrs = [for i in range(2) : cidrsubnet(var.vpc_cidr, 4, i + 8)]

  # Tag that the AWS-managed EMR service policy (AmazonEMRServicePolicy_v2) requires on the
  # subnets and security groups an EMR cluster uses.
  emr_managed_policy_tag = { "for-use-with-amazon-emr-managed-policies" = "true" }
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = "${var.name_prefix}-vpc" }

  lifecycle {
    precondition {
      condition     = length(data.aws_availability_zones.available.names) == 2
      error_message = "Both availability_zone_ids must be available Availability Zones of the Region."
    }
  }
}

# Flow logs to S3. The destination bucket ARN comes from the logs bucket policy output of the data
# module, so the delivery permissions exist before the flow log is created.
resource "aws_flow_log" "vpc" {
  vpc_id                   = aws_vpc.this.id
  traffic_type             = "ALL"
  log_destination_type     = "s3"
  log_destination          = "${var.flow_log_bucket_arn}/${var.flow_log_prefix}"
  max_aggregation_interval = 600

  tags = { Name = "${var.name_prefix}-vpc-flow-logs" }
}

# The default security group is left with no rules, so nothing can use it by accident.
resource "aws_default_security_group" "this" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-default-sg-unused" }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-igw" }
}

resource "aws_subnet" "public" {
  count = 2

  vpc_id            = aws_vpc.this.id
  cidr_block        = local.public_cidrs[count.index]
  availability_zone = local.azs[count.index]

  # Required for the transient EMR nodes in a public subnet without a NAT gateway (EMR instances
  # need an outbound path to the EMR service). ECS tasks set assign_public_ip explicitly. Nothing
  # in these subnets accepts inbound traffic except from the ALB (tasks) or the rules EMR manages.
  map_public_ip_on_launch = true

  tags = merge(local.emr_managed_policy_tag, {
    Name = "${var.name_prefix}-public-${local.azs[count.index]}"
    Tier = "public"
  })
}

resource "aws_subnet" "private" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  cidr_block              = local.private_cidrs[count.index]
  availability_zone       = local.azs[count.index]
  map_public_ip_on_launch = false

  tags = {
    Name = "${var.name_prefix}-private-${local.azs[count.index]}"
    Tier = "private"
  }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-public-rt" }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.this.id
}

resource "aws_route_table_association" "public" {
  count = 2

  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

# Private route table: local routes and the gateway endpoints only. No internet route.
resource "aws_route_table" "private" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-private-rt" }
}

resource "aws_route_table_association" "private" {
  count = 2

  subnet_id      = aws_subnet.private[count.index].id
  route_table_id = aws_route_table.private.id
}

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${data.aws_region.current.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.public.id, aws_route_table.private.id]

  tags = { Name = "${var.name_prefix}-s3-gateway" }
}

resource "aws_vpc_endpoint" "dynamodb" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${data.aws_region.current.region}.dynamodb"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.public.id, aws_route_table.private.id]

  tags = { Name = "${var.name_prefix}-dynamodb-gateway" }
}

# ------------------------------------------------------------------------------------------------
# Security groups. Rules are separate resources (no inline blocks), so rules that EMR adds to its
# managed groups are never removed by Terraform.
# ------------------------------------------------------------------------------------------------

resource "aws_security_group" "alb" {
  name        = "${var.name_prefix}-alb"
  description = "ALB: HTTPS and the HTTP redirect from allowed_ingress_cidrs only"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-alb" }
}

resource "aws_security_group" "service" {
  for_each = toset(["query-api", "evidence-graph-api", "job-worker"])

  name        = "${var.name_prefix}-${each.key}"
  description = each.key == "job-worker" ? "job-worker task: no ingress" : "${each.key} task: ingress from the ALB only"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-${each.key}" }
}

resource "aws_security_group" "neptune" {
  name        = "${var.name_prefix}-neptune"
  description = "Neptune: port ${var.neptune_port} from the service tasks, the graph-loader task and the EMR nodes only"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-neptune" }
}

# One-off graph-loader task (repair 01 ruling R4): no ingress; egress HTTPS (image pull from public
# ECR, CloudWatch Logs) and the Neptune port only.
resource "aws_security_group" "graph_loader" {
  name        = "${var.name_prefix}-graph-loader"
  description = "graph-loader task: no ingress; egress HTTPS and Neptune only"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${var.name_prefix}-graph-loader" }
}

# EMR-managed security groups for the transient cluster (primary and core). EMR adds and removes
# its own rules on these groups; revoke_rules_on_delete breaks the cross-references EMR creates so
# that terraform destroy can delete them.
resource "aws_security_group" "emr" {
  for_each = toset(["primary", "core"])

  name                   = "${var.name_prefix}-emr-${each.key}"
  description            = "EMR-managed ${each.key} security group for transient clusters"
  vpc_id                 = aws_vpc.this.id
  revoke_rules_on_delete = true

  tags = merge(local.emr_managed_policy_tag, { Name = "${var.name_prefix}-emr-${each.key}" })
}

locals {
  api_ports = {
    "query-api"          = var.service_ports.query_api
    "evidence-graph-api" = var.service_ports.evidence_graph_api
  }
}

# ALB ingress: 443 and 80 (redirect to HTTPS) from each allowed CIDR. No 0.0.0.0/0 (variable
# validation refuses it).
resource "aws_vpc_security_group_ingress_rule" "alb" {
  for_each = { for pair in setproduct(var.allowed_ingress_cidrs, [443, 80]) : "${pair[0]}-${pair[1]}" => pair }

  security_group_id = aws_security_group.alb.id
  description       = "allowed client CIDR, port ${each.value[1]}"
  cidr_ipv4         = each.value[0]
  ip_protocol       = "tcp"
  from_port         = each.value[1]
  to_port           = each.value[1]
}

resource "aws_vpc_security_group_egress_rule" "alb_to_service" {
  for_each = local.api_ports

  security_group_id            = aws_security_group.alb.id
  description                  = "to ${each.key} tasks"
  referenced_security_group_id = aws_security_group.service[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = each.value
  to_port                      = each.value
}

resource "aws_vpc_security_group_ingress_rule" "service_from_alb" {
  for_each = local.api_ports

  security_group_id            = aws_security_group.service[each.key].id
  description                  = "from the ALB only"
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = each.value
  to_port                      = each.value
}

# Task egress: HTTPS to AWS APIs (ECR, CloudWatch Logs, SQS, SSM, S3, DynamoDB) and the external
# LLM and embedding APIs. A wildcard destination is required: without a NAT gateway or interface
# endpoints these are public endpoints whose addresses are not fixed.
resource "aws_vpc_security_group_egress_rule" "service_https" {
  for_each = aws_security_group.service

  security_group_id = each.value.id
  description       = "HTTPS to AWS APIs and the LLM and embedding APIs"
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_egress_rule" "service_to_neptune" {
  for_each = aws_security_group.service

  security_group_id            = each.value.id
  description                  = "to Neptune"
  referenced_security_group_id = aws_security_group.neptune.id
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_service" {
  for_each = aws_security_group.service

  security_group_id            = aws_security_group.neptune.id
  description                  = "from ${each.key} tasks"
  referenced_security_group_id = each.value.id
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
}

# Graph-loader egress. A wildcard HTTPS destination is required for the same reason as the service
# tasks: public ECR and CloudWatch Logs are public endpoints without a NAT gateway or interface
# endpoints.
resource "aws_vpc_security_group_egress_rule" "graph_loader_https" {
  security_group_id = aws_security_group.graph_loader.id
  description       = "HTTPS to public ECR (image pull) and CloudWatch Logs"
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_egress_rule" "graph_loader_to_neptune" {
  security_group_id            = aws_security_group.graph_loader.id
  description                  = "to Neptune (loader API)"
  referenced_security_group_id = aws_security_group.neptune.id
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_graph_loader" {
  security_group_id            = aws_security_group.neptune.id
  description                  = "from the graph-loader task"
  referenced_security_group_id = aws_security_group.graph_loader.id
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
}

# Neptune egress (Phase 14 window repair 02, ruling R1). A Neptune bulk load makes the cluster read
# the load files from S3 itself, through the S3 gateway endpoint on the private route table. With no
# egress rule the security group drops that traffic and POST /loader times out. Only HTTPS to the
# Region's S3 managed prefix list is allowed (the prefix list the gateway endpoint routes); the
# prefix list is looked up by name through a data source, never as a literal ID. Neptune needs no
# other outbound path: it has no internet route, and the loader role is assumed by the Neptune
# service, not from inside the VPC.
data "aws_prefix_list" "s3" {
  name = "com.amazonaws.${data.aws_region.current.region}.s3"
}

resource "aws_vpc_security_group_egress_rule" "neptune_to_s3" {
  security_group_id = aws_security_group.neptune.id
  description       = "HTTPS to S3 through the gateway endpoint (bulk-load file reads)"
  prefix_list_id    = data.aws_prefix_list.s3.id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443

  lifecycle {
    precondition {
      condition     = data.aws_prefix_list.s3.id == aws_vpc_endpoint.s3.prefix_list_id
      error_message = "The S3 prefix list found by name must be the one the S3 gateway endpoint routes."
    }
  }
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_emr" {
  for_each = aws_security_group.emr

  security_group_id            = aws_security_group.neptune.id
  description                  = "from the EMR ${each.key} nodes"
  referenced_security_group_id = each.value.id
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
}

# EMR nodes need outbound access to the EMR service, S3, and the Region's EMR software
# repositories; EMR documents an allow-all egress rule on its managed groups.
# Audit (Phase 14 window repair 02, ruling R2): kept as is. The default outbound rule of the
# EMR-managed primary and core groups is allow-all, and EMR's documentation does not list a
# narrower outbound set that a cluster is guaranteed to start with (node-to-node traffic in
# multi-node mode, the EMR service, S3 through the gateway endpoint, the EMR software buckets,
# CloudWatch, Neptune). Those destinations are public AWS endpoints whose addresses are not fixed
# without a NAT gateway or interface endpoints, so a narrower rule is not attempted for a transient
# cluster that lives a few hours.
resource "aws_vpc_security_group_egress_rule" "emr_all" {
  for_each = aws_security_group.emr

  security_group_id = each.value.id
  description       = "EMR-managed group: outbound to AWS services"
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
}
