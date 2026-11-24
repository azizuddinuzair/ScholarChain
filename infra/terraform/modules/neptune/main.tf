# Neptune: one cluster with one instance of the smallest burstable class the pinned engine version
# supports in this Region, in the private subnets, reachable only from the service tasks and the
# EMR node (network module). IAM database authentication on (the runtime roles hold only
# neptune-db:connect and neptune-db:ReadDataViaQuery). Storage encrypted with the AWS-managed
# aws/rds key (no customer-managed KMS key). In transit: Neptune engine versions from 1.0.4.0 on
# accept HTTPS/TLS connections only (assumption from the Neptune documentation; verify in the AWS
# window); the storage adapter connects over https.
#
# Instance class choice: Neptune's smallest classes are the burstable db.t4g.medium and
# db.t3.medium (2 vCPU, 4 GiB each). db.t4g.medium (Graviton) is preferred because its hourly price
# is lower (assumption, verify in the Neptune pricing page); db.t3.medium is the fallback when the
# pinned engine version does not offer t4g in this Region. The plan-time data source below fails
# the plan if neither is orderable, instead of failing at apply.

data "aws_neptune_engine_version" "pinned" {
  engine  = "neptune"
  version = var.engine_version
}

data "aws_neptune_orderable_db_instance" "smallest_burstable" {
  engine                     = "neptune"
  engine_version             = data.aws_neptune_engine_version.pinned.version
  preferred_instance_classes = var.preferred_instance_classes
}

locals {
  # Parameter group family of the pinned version, for example neptune1.4 for 1.4.5.0.
  parameter_group_family = "neptune${join(".", slice(split(".", var.engine_version), 0, 2))}"

  cluster_identifier = "${var.name_prefix}-neptune"
}

resource "aws_neptune_subnet_group" "this" {
  name        = "${var.name_prefix}-neptune"
  description = "Private subnets of the ${var.name_prefix} Neptune cluster"
  subnet_ids  = var.subnet_ids

  tags = { Name = "${var.name_prefix}-neptune" }
}

resource "aws_neptune_cluster_parameter_group" "this" {
  name        = "${var.name_prefix}-neptune-cluster"
  family      = local.parameter_group_family
  description = "Cluster parameters of ${var.name_prefix} Neptune"

  # Audit logging on (resume 01, checkov CKV_AWS_101), exported to CloudWatch Logs. The log group is
  # created below with a retention, so Neptune does not create one that never expires and that
  # terraform destroy would leave behind.
  parameter {
    name  = "neptune_enable_audit_log"
    value = "1"
  }

  tags = { Name = "${var.name_prefix}-neptune-cluster" }
}

resource "aws_neptune_parameter_group" "this" {
  name        = "${var.name_prefix}-neptune-instance"
  family      = local.parameter_group_family
  description = "Instance parameters of ${var.name_prefix} Neptune"

  # Server-side bound on runaway queries (the client template timeout is 5 s).
  parameter {
    name  = "neptune_query_timeout"
    value = tostring(var.query_timeout_ms)
  }

  tags = { Name = "${var.name_prefix}-neptune-instance" }
}

# Log group Neptune exports the audit log to (/aws/neptune/<cluster identifier>/audit).
resource "aws_cloudwatch_log_group" "audit" {
  name              = "/aws/neptune/${local.cluster_identifier}/audit"
  retention_in_days = var.audit_log_retention_days

  tags = { Name = "${var.name_prefix}-neptune-audit" }
}

resource "aws_neptune_cluster" "this" {
  cluster_identifier                   = local.cluster_identifier
  engine                               = "neptune"
  engine_version                       = data.aws_neptune_engine_version.pinned.version
  port                                 = var.port
  neptune_subnet_group_name            = aws_neptune_subnet_group.this.name
  neptune_cluster_parameter_group_name = aws_neptune_cluster_parameter_group.this.name
  vpc_security_group_ids               = [var.security_group_id]
  iam_database_authentication_enabled  = true
  iam_roles                            = [var.loader_role_arn]
  storage_encrypted                    = true
  backup_retention_period              = var.backup_retention_days
  preferred_backup_window              = "07:00-07:30"
  preferred_maintenance_window         = "sun:08:00-sun:08:30"
  copy_tags_to_snapshot                = true
  deletion_protection                  = var.deletion_protection
  skip_final_snapshot                  = var.skip_final_snapshot
  final_snapshot_identifier            = var.skip_final_snapshot ? null : "${var.name_prefix}-neptune-final"
  allow_major_version_upgrade          = false
  apply_immediately                    = true
  enable_cloudwatch_logs_exports       = ["audit"]

  tags = { Name = "${var.name_prefix}-neptune" }

  depends_on = [aws_cloudwatch_log_group.audit]
}

resource "aws_neptune_cluster_instance" "this" {
  identifier                   = "${var.name_prefix}-neptune-1"
  cluster_identifier           = aws_neptune_cluster.this.id
  engine                       = "neptune"
  engine_version               = data.aws_neptune_engine_version.pinned.version
  instance_class               = data.aws_neptune_orderable_db_instance.smallest_burstable.instance_class
  neptune_parameter_group_name = aws_neptune_parameter_group.this.name
  auto_minor_version_upgrade   = false
  apply_immediately            = true

  tags = { Name = "${var.name_prefix}-neptune-1" }
}
