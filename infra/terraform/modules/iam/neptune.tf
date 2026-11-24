# Neptune bulk-loader role: assumed by Neptune (service principal rds.amazonaws.com) and attached to
# the cluster. It reads only the load-file prefix of the data bucket (through the S3 gateway
# endpoint). Its ARN is SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN.

data "aws_iam_policy_document" "neptune_loader_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["rds.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }
  }
}

resource "aws_iam_role" "neptune_loader" {
  name               = "${var.name_prefix}-neptune-loader"
  description        = "Assumed by Neptune to read the bulk-load files under the load-file prefix"
  assume_role_policy = data.aws_iam_policy_document.neptune_loader_trust.json

  tags = { Name = "${var.name_prefix}-neptune-loader" }
}

data "aws_iam_policy_document" "neptune_loader" {
  statement {
    sid       = "ReadLoadFiles"
    actions   = ["s3:GetObject"]
    resources = ["${var.bucket_arns["data"]}/${var.neptune_load_prefix}*"]
  }

  statement {
    sid       = "ListLoadPrefix"
    actions   = ["s3:ListBucket"]
    resources = [var.bucket_arns["data"]]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${var.neptune_load_prefix}*"]
    }
  }

  statement {
    sid       = "BucketLocation"
    actions   = ["s3:GetBucketLocation"]
    resources = [var.bucket_arns["data"]]
  }
}

resource "aws_iam_role_policy" "neptune_loader" {
  name   = "read-load-prefix"
  role   = aws_iam_role.neptune_loader.id
  policy = data.aws_iam_policy_document.neptune_loader.json
}
