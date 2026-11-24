# EMR security configuration for the transient clusters that scripts/run-bounded-pipeline.sh creates.
# Terraform defines no long-running cluster: roles and the instance profile are in the iam module,
# security groups and subnets in the network module, buckets and the log prefix in the data module.
#
# At rest:
#   - EMRFS data in S3: SSE-S3 (AWS-managed keys). The buckets also default to SSE-S3.
#   - Local disks (instance store, EBS root and HDFS volumes): NOT configured here. EMR local-disk
#     encryption needs a customer-managed KMS key or a custom key provider, and the fixed facts
#     allow AWS-managed keys only. The nodes' EBS volumes are encrypted only if the account's EBS
#     encryption-by-default setting is on (a human check in the window). The transient nodes hold
#     only copies of reproducible data (the DBLP slice, intermediate outputs, HDFS blocks and
#     checkpoints) and are terminated after the last step.
#
# In transit: NOT configured (EnableInTransitEncryption = false). EMR in-transit encryption needs
#   TLS certificates (with their private key) delivered as a PEM bundle in S3 or by a custom
#   provider; a key in S3 or in source would be secret material that the fixed facts keep out of
#   this configuration, and ACM cannot export one. With the default emr_mode = multi-node (resume 01
#   ruling R3: 1 primary + 2 core), node-to-node traffic (HDFS block transfer, YARN, Spark shuffle)
#   is therefore NOT encrypted. It stays inside the VPC, between instances in the EMR-managed
#   security groups of one public subnet, for the few hours of a transient cluster, and carries only
#   the public DBLP slice and data derived from it (no secrets, no personal data beyond what DBLP
#   publishes). Traffic to S3 (EMRFS) and to the EMR service uses HTTPS, and the data buckets deny
#   non-TLS requests (aws:SecureTransport). Neptune is not called by the batch jobs. Accepted risk,
#   recorded in infra/terraform/README.md.
#
# IMDSv2: required (hop limit 1) when var.require_imdsv2, so instance credentials cannot be read
#   through IMDSv1 (assumption: the pinned release supports this security-configuration field;
#   verify when the first cluster starts in the window).

locals {
  configuration = merge(
    {
      EncryptionConfiguration = {
        EnableInTransitEncryption = false
        EnableAtRestEncryption    = true
        AtRestEncryptionConfiguration = {
          S3EncryptionConfiguration = {
            EncryptionMode = "SSE-S3"
          }
        }
      }
    },
    {
      for k, v in {
        InstanceMetadataServiceConfiguration = {
          MinimumInstanceMetadataServiceVersion = 2
          HttpPutResponseHopLimit               = 1
        }
      } : k => v if var.require_imdsv2
    },
  )
}

resource "aws_emr_security_configuration" "this" {
  name          = "${var.name_prefix}-emr"
  configuration = jsonencode(local.configuration)
}
