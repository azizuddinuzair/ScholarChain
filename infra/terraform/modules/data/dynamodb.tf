# DynamoDB tables used by the storage module. All on-demand (no provisioned capacity to bound or
# pay for while idle), point-in-time recovery on, default encryption at rest (AWS-owned key; no
# customer-managed KMS key), and deletion protection from var.deletion_protection.
#
# Key schemas come from the code, not from this file:
#   - The five dynamodb-items-v1 tables: core DynamoContract.scala (enum DynamoTable). Every key
#     attribute is a string; no table has a secondary index; QuerySession has TTL expiresAt.
#     The query audit store writes QuerySession and EvidenceBundle (there is no separate audit
#     table). The live adapter refuses to start unless all five names are set.
#   - The two Phase 10 service tables: storage DynamoVersionedTable.scala (partition key pk, string,
#     no sort key, TTL expiresAt). Job records and answers share the jobs table.

locals {
  dynamodb_tables = {
    run-ledger = {
      logical       = "RunLedger"
      hash_key      = "runId"
      range_key     = "entryKey"
      ttl_attribute = null
    }
    entity-link-cache = {
      logical       = "EntityLinkCache"
      hash_key      = "mentionId"
      range_key     = "researcherId"
      ttl_attribute = null
    }
    query-session = {
      logical       = "QuerySession"
      hash_key      = "queryId"
      range_key     = "sessionKey"
      ttl_attribute = "expiresAt"
    }
    evidence-bundle = {
      logical       = "EvidenceBundle"
      hash_key      = "queryId"
      range_key     = "evidenceId"
      ttl_attribute = null
    }
    artifact-registry = {
      logical       = "ArtifactRegistry"
      hash_key      = "artifactKind"
      range_key     = "artifactId"
      ttl_attribute = null
    }
    idempotency = {
      logical       = "idempotency"
      hash_key      = "pk"
      range_key     = null
      ttl_attribute = "expiresAt"
    }
    jobs = {
      logical       = "jobs"
      hash_key      = "pk"
      range_key     = null
      ttl_attribute = "expiresAt"
    }
  }
}

resource "aws_dynamodb_table" "this" {
  for_each = local.dynamodb_tables

  name                        = "${var.name_prefix}-${each.key}"
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = each.value.hash_key
  range_key                   = each.value.range_key
  deletion_protection_enabled = var.deletion_protection

  attribute {
    name = each.value.hash_key
    type = "S"
  }

  dynamic "attribute" {
    for_each = each.value.range_key == null ? [] : [each.value.range_key]
    content {
      name = attribute.value
      type = "S"
    }
  }

  dynamic "ttl" {
    for_each = each.value.ttl_attribute == null ? [] : [each.value.ttl_attribute]
    content {
      attribute_name = ttl.value
      enabled        = true
    }
  }

  point_in_time_recovery {
    enabled = true
  }

  server_side_encryption {
    # false = DynamoDB default encryption with an AWS-owned key (no customer-managed KMS key).
    enabled = false
  }

  tags = { Name = "${var.name_prefix}-${each.key}", LogicalTable = each.value.logical }
}
