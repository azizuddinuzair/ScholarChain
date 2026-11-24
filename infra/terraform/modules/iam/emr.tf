# EMR roles for transient clusters created by scripts/run-bounded-pipeline.sh.
#
# - Service role: the AWS-managed AmazonEMRServicePolicy_v2, which scopes EMR's EC2 actions to
#   resources tagged for-use-with-amazon-emr-managed-policies=true (the subnets and EMR security
#   groups in the network module carry that tag). A hand-written equivalent would be long and easy
#   to get wrong; the managed v2 policy is the AWS-recommended scoped policy. Inline: iam:PassRole
#   for this environment's EC2 instance role only.
# - EC2 instance role and instance profile: S3 access to the project prefixes the Hadoop driver and
#   the Spark job read and write, the EMR log prefix, and the Region's AWS-owned EMR software
#   buckets. No DynamoDB, SQS, Neptune data, or LLM access (the batch jobs use none).

data "aws_iam_policy_document" "emr_service_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["elasticmapreduce.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${var.partition}:elasticmapreduce:${var.region}:${var.account_id}:*"]
    }
  }
}

resource "aws_iam_role" "emr_service" {
  name               = "${var.name_prefix}-emr-service"
  description        = "EMR service role for transient clusters"
  assume_role_policy = data.aws_iam_policy_document.emr_service_trust.json

  tags = { Name = "${var.name_prefix}-emr-service" }
}

resource "aws_iam_role_policy_attachment" "emr_service_v2" {
  role       = aws_iam_role.emr_service.name
  policy_arn = "arn:${var.partition}:iam::aws:policy/service-role/AmazonEMRServicePolicy_v2"
}

data "aws_iam_policy_document" "emr_service_pass_role" {
  statement {
    sid       = "PassOwnInstanceRole"
    actions   = ["iam:PassRole"]
    resources = [aws_iam_role.emr_ec2.arn]

    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role_policy" "emr_service_pass_role" {
  name   = "pass-instance-role"
  role   = aws_iam_role.emr_service.id
  policy = data.aws_iam_policy_document.emr_service_pass_role.json
}

data "aws_iam_policy_document" "emr_ec2_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "emr_ec2" {
  name               = "${var.name_prefix}-emr-ec2"
  description        = "EC2 instance role of transient EMR nodes: project S3 prefixes and EMR logs"
  assume_role_policy = data.aws_iam_policy_document.emr_ec2_trust.json

  tags = { Name = "${var.name_prefix}-emr-ec2" }
}

locals {
  data_bucket = var.bucket_arns["data"]

  # Prefixes the batch jobs read: raw inputs, jars and config, ER decisions, and the Hadoop and
  # graph outputs (Spark reads Hadoop outputs; reruns read earlier manifests).
  emr_read_prefixes = ["raw/", "artifacts/", "er-decisions/", "hadoop/", "graph/"]
  # Prefixes the batch jobs write: Hadoop outputs and graph outputs only.
  emr_write_prefixes = ["hadoop/", "graph/"]
}

data "aws_iam_policy_document" "emr_ec2" {
  statement {
    sid       = "ReadProjectPrefixes"
    actions   = ["s3:GetObject"]
    resources = [for p in local.emr_read_prefixes : "${local.data_bucket}/${p}*"]
  }

  statement {
    sid = "WriteOutputPrefixes"
    # DeleteObject: the Hadoop and Spark S3 output committers write temporary objects under the
    # output prefix and delete them on commit or abort. Scoped to the two output prefixes.
    actions   = ["s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"]
    resources = [for p in local.emr_write_prefixes : "${local.data_bucket}/${p}*"]
  }

  statement {
    sid       = "ListProjectPrefixes"
    actions   = ["s3:ListBucket", "s3:ListBucketMultipartUploads"]
    resources = [local.data_bucket]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values = concat(
        [for p in local.emr_read_prefixes : "${p}*"],
        [for p in local.emr_read_prefixes : trimsuffix(p, "/")],
      )
    }
  }

  statement {
    sid       = "BucketLocation"
    actions   = ["s3:GetBucketLocation"]
    resources = [local.data_bucket, var.bucket_arns["logs"]]
  }

  statement {
    sid       = "WriteEmrLogs"
    actions   = ["s3:PutObject"]
    resources = ["${var.bucket_arns["logs"]}/${var.emr_log_prefix}*"]
  }

  statement {
    sid = "ReadAwsOwnedEmrSoftwareBuckets"
    # AWS-owned buckets from which EMR nodes fetch software and repository metadata in this Region
    # (names from the EMR documentation on S3 endpoint policies; assumption, verify in the AWS
    # window). The bucket names are AWS-defined, so they cannot be narrowed further.
    actions = ["s3:GetObject"]
    resources = [
      "arn:${var.partition}:s3:::repo.${var.region}.emr.amazonaws.com/*",
      "arn:${var.partition}:s3:::${var.region}.elasticmapreduce/*",
      "arn:${var.partition}:s3:::prod.${var.region}.appinfo.src/*",
    ]
  }

  statement {
    sid = "DescribeOwnClusters"
    # Transient cluster IDs are not known in advance, so the resource is every cluster in this
    # account and Region; the actions are read-only.
    actions = [
      "elasticmapreduce:DescribeCluster",
      "elasticmapreduce:ListBootstrapActions",
      "elasticmapreduce:ListInstanceGroups",
      "elasticmapreduce:ListInstances",
      "elasticmapreduce:ListSteps",
    ]
    resources = ["arn:${var.partition}:elasticmapreduce:${var.region}:${var.account_id}:cluster/*"]
  }
}

resource "aws_iam_role_policy" "emr_ec2" {
  name   = "project-s3"
  role   = aws_iam_role.emr_ec2.id
  policy = data.aws_iam_policy_document.emr_ec2.json
}

resource "aws_iam_instance_profile" "emr_ec2" {
  name = "${var.name_prefix}-emr-ec2"
  role = aws_iam_role.emr_ec2.name

  tags = { Name = "${var.name_prefix}-emr-ec2" }
}
