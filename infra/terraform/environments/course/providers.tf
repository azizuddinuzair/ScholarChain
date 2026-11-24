# AWS provider for the course environment.
#
# Credentials come from the AWS profile in the human's launch shell (the bootstrap identity). No
# credential, profile name, or account ID is written in this configuration. The account ID is read
# at plan time through data.aws_caller_identity and is never hardcoded.

provider "aws" {
  region = var.aws_region

  # Every taggable resource receives these tags (course, project, environment, owner, cost center,
  # expiration date). Resources add only a Name tag and, where needed, functional tags.
  default_tags {
    tags = local.default_tags
  }
}

data "aws_caller_identity" "current" {}

data "aws_region" "current" {}

data "aws_partition" "current" {}
