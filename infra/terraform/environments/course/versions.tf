# Terraform and provider version pins for the course environment.
#
# The AWS provider is pinned to one exact version; .terraform.lock.hcl (written by terraform init)
# records its checksums and must be committed with this file. Change the pin only by a reviewed
# change followed by `terraform init -upgrade` and a new plan.
#
# hashicorp/tls (step 2, Phase 12b) generates the self-signed ALB certificate. Its private key
# exists only in the local state (see backend.tf and infra/terraform/README.md).

terraform {
  required_version = ">= 1.17.0, < 1.18.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.73.0"
    }
    tls = {
      source  = "hashicorp/tls"
      version = "= 4.4.2"
    }
  }
}
