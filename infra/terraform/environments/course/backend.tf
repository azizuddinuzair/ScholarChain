# State backend for the course environment: LOCAL.
#
# Why local: the course environment lives for one bounded window (about 24 hours), is operated by
# one human from one workstation, and is destroyed by scripts/cleanup.sh at the end of the window.
# A remote backend would need its own bucket and lock to exist before this configuration, outside
# Terraform's own lifecycle, for no concurrency benefit.
#
# The local state holds sensitive values (for example the self-signed ALB private key added in
# step 2). It never leaves the workstation, is gitignored (*.tfstate*), and is never printed,
# copied into reports, or named on a command line by an agent.
#
# Remote design for a persistent environment (documented, not used here; see
# infra/terraform/README.md): an S3 backend in a separate bootstrap stack, bucket versioning,
# SSE-S3, public access blocked, TLS-only bucket policy, S3 native state locking
# (use_lockfile = true), one state key per environment, and access limited to the deployment
# identity.

terraform {
  backend "local" {}
}
