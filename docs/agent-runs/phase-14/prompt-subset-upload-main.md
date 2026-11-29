# Phase 14 work order: a runnable vector-subset uploader before window 2

Human architect: Uzair Azizuddin. Date: 2026-11-29. Mode: LIGHTWEIGHT. Cost $0. No AWS calls by agents (the human
runs the main in the window). All safety rules of prompt-retrieval-repair.md apply. Reports: write nothing under
docs/agent-runs/; save each report verbatim in the scratchpad and print the paths at the end. Unattended.

Finding: SubsetUpload (modules/storage/src/main/scala/scholarchain/storage/vector/SubsetUpload.scala) puts the
snapshot files under the manifest prefix AND each text object under its v2 textKey, with the required metadata. It
has no main. In window 1 the human uploaded only the snapshot with `aws s3 sync`, so the text objects were most
likely missing and the semantic stage could not read context.

## Step 1: storage-engineer
1. Add a main (e.g. scholarchain.storage.vector.SubsetUploadMain) that calls SubsetUpload.upload against real S3 with
   the default AWS credential chain. Arguments: --bucket (required; the course RAG bucket from the Terraform
   outputs), --region (required), --manifest-key (required; the vector_subset_s3_key the services read),
   --snapshot-dir (the local snapshot directory), the local text source it needs (say exactly which directory under
   target/ holds the texts, from code and manifests, never guessed), --dry-run (lists what would be put, counts and
   bytes, no network call), and whatever the RunLedger needs (an argument for the DynamoDB table, or a documented
   local ledger option if the table is not required for the services to work). Refuse a bucket or manifest key that
   is missing, and refuse a snapshot whose manifest SHA-256 or model version does not match.
2. Output: per-category counts (snapshot files and texts: put, skipped as identical, failed), bytes, and exit
   non-zero on any failure. Idempotent reruns skip identical objects. Bounded retries with backoff for transient
   network errors (window 1 saw AWS_IO_SOCKET_CLOSED on large files), and at most 2 concurrent puts.
3. Tests with fakes: argument validation, dry run makes no call, a rerun skips identical objects, one failure gives
   a non-zero exit.
4. In the report, give the exact human command for the window, using sbt runMain with the AWS profile, the bucket
   scholarchain-course-rag-uzair-1124, region us-east-2, manifest key
   vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot/vector-subset-manifest.json
   and the local snapshot target/vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot,
   plus the dry-run form. Run the dry run locally (no network) and paste its counts.
Done when: tests pass and a full `sbt check` passes after the last edit (tail pasted).

## Step 2: code-reviewer (one round)
Check: the main uses only SubsetUpload (no second upload path), refuses wrong inputs, the dry run makes no network
call, retries are bounded, no credentials are read or printed, tests would fail if the behaviour broke.
APPROVE or REQUEST_CHANGES (majors only).
