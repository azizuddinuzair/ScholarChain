# Phase 14 window repair 03: API start-up in AWS mode, and EMR tags

Date: 2026-11-25, about 19:05 CST. Human architect: Uzair Azizuddin.
Sources (human-run evidence in the window): after repair 02 (Neptune egress) was applied with new images for commit
164188459d2d, both API services still fail /readyz with 503 and ECS keeps replacing them. query-api logs:
{"level":"ERROR","service":"query-api","event":"load-failed","component":"workflow","reason":"no --graph-run-id and no
vectorSubset.serving.localDir (SCHOLARCHAIN_VECTOR_SUBSET_DIR)"}. The vector subset is uploaded to the RAG bucket at
the key in Terraform variable vector_subset_s3_key (11 objects, 47,314,967 bytes, checksums matched); the task
environment has SCHOLARCHAIN_GRAPH_BACKEND=neptune, SCHOLARCHAIN_STORES=aws, SCHOLARCHAIN_VECTOR_BACKEND=inprocess.
Repair 02 step A (R4) found that both services look for a local graph folder at start-up. Separately,
run-bounded-pipeline.sh failed a second time at STEP 06: EMR rejected RunJobFlow with "Mutliple tags cannot have same
key" (ManagedBy appears twice: the default tags and the script's own tag). Nothing was created either time.

## Human rulings
R1. In AWS mode (graph backend neptune, stores aws), both APIs must start and become ready without any local graph
    folder or local vector directory: the graph comes from Neptune through the graph port; query-api loads the vector
    subset from S3 (the configured RAG bucket and manifest key) at start-up; anything else they need at start-up comes
    from configuration, Neptune, S3 or DynamoDB. /readyz reports ready when its real dependencies are reachable and
    loaded. If a graph run ID is genuinely required (for example for evidence IDs), it comes from configuration (the
    Phase 7 load run ID), not from a command-line flag.
R2. Smallest correct fix, in this order of preference: (a) wiring only (Terraform environment variables matching
    existing config keys, for example the vector subset serving source and S3 manifest key); (b) a code change in the
    owning module(s), with tests showing an AWS-mode composition with no local folders becomes ready (fakes only).
R3. EMR tags: no duplicate keys in the tag list run-bounded-pipeline.sh sends (the script's own provenance tag uses a
    distinct key, for example LaunchedBy); the script checks for duplicate keys before calling the CLI; --dry-run shows
    the final tag list.
R4. No change to IAM beyond what R1 strictly needs (justify any), no stateful change, no new library.

## Steps (fresh context each, one at a time; route BLOCKED-ON to the named owner and continue)
A. infra-engineer (infra/**, scripts/**): contract check of what the API start-up path reads (modules/services,
   modules/rag, modules/storage, config/) versus the task environment in Terraform; fix wiring if (a) suffices; R3.
   Validation: fmt -check, validate, checkov, bash -n, the pipeline --dry-run with AWS_PROFILE=dryrun-noop. If code
   must change, return BLOCKED-ON with the exact owner and defect (service-engineer for modules/services,
   storage-engineer for modules/storage, rag-engineer for modules/rag, domain-engineer for config keys).
B. The routed owner(s), if any: the code fix with tests; module tests after the last edit.
C. If any sbt-built file changed: one `bash scripts/check.sh` run by the last implementing agent, tail pasted.
D. code-reviewer (read-only, one round): R1-R4 met; APPROVE or REQUEST_CHANGES with severity, file:line, failing input
   and owner.
Paste docs/agent-runs/phase-12/prompt.md (command forms, report rules), this file, the repair 02 step A report and the
earlier reports of this session into each prompt.

## Records
Append to docs/agent-runs/phase-14/agent-report.md and review-report.md under "# Window repair 03" with the Edit tool.
Then stop.
cat > docs/agent-runs/phase-14/repair-03.md <<'REPAIR_EOF'
# Phase 14 window repair 03: API start-up in AWS mode, and EMR tags

Date: 2026-11-25, about 19:05 CST. Human architect: Uzair Azizuddin.
Sources (human-run evidence in the window): after repair 02 (Neptune egress) was applied with new images for commit
164188459d2d, both API services still fail /readyz with 503 and ECS keeps replacing them. query-api logs:
{"level":"ERROR","service":"query-api","event":"load-failed","component":"workflow","reason":"no --graph-run-id and no
vectorSubset.serving.localDir (SCHOLARCHAIN_VECTOR_SUBSET_DIR)"}. The vector subset is uploaded to the RAG bucket at
the key in Terraform variable vector_subset_s3_key (11 objects, 47,314,967 bytes, checksums matched); the task
environment has SCHOLARCHAIN_GRAPH_BACKEND=neptune, SCHOLARCHAIN_STORES=aws, SCHOLARCHAIN_VECTOR_BACKEND=inprocess.
Repair 02 step A (R4) found that both services look for a local graph folder at start-up. Separately,
run-bounded-pipeline.sh failed a second time at STEP 06: EMR rejected RunJobFlow with "Mutliple tags cannot have same
key" (ManagedBy appears twice: the default tags and the script's own tag). Nothing was created either time.

## Human rulings
R1. In AWS mode (graph backend neptune, stores aws), both APIs must start and become ready without any local graph
    folder or local vector directory: the graph comes from Neptune through the graph port; query-api loads the vector
    subset from S3 (the configured RAG bucket and manifest key) at start-up; anything else they need at start-up comes
    from configuration, Neptune, S3 or DynamoDB. /readyz reports ready when its real dependencies are reachable and
    loaded. If a graph run ID is genuinely required (for example for evidence IDs), it comes from configuration (the
    Phase 7 load run ID), not from a command-line flag.
R2. Smallest correct fix, in this order of preference: (a) wiring only (Terraform environment variables matching
    existing config keys, for example the vector subset serving source and S3 manifest key); (b) a code change in the
    owning module(s), with tests showing an AWS-mode composition with no local folders becomes ready (fakes only).
R3. EMR tags: no duplicate keys in the tag list run-bounded-pipeline.sh sends (the script's own provenance tag uses a
    distinct key, for example LaunchedBy); the script checks for duplicate keys before calling the CLI; --dry-run shows
    the final tag list.
R4. No change to IAM beyond what R1 strictly needs (justify any), no stateful change, no new library.

## Steps (fresh context each, one at a time; route BLOCKED-ON to the named owner and continue)
A. infra-engineer (infra/**, scripts/**): contract check of what the API start-up path reads (modules/services,
   modules/rag, modules/storage, config/) versus the task environment in Terraform; fix wiring if (a) suffices; R3.
   Validation: fmt -check, validate, checkov, bash -n, the pipeline --dry-run with AWS_PROFILE=dryrun-noop. If code
   must change, return BLOCKED-ON with the exact owner and defect (service-engineer for modules/services,
   storage-engineer for modules/storage, rag-engineer for modules/rag, domain-engineer for config keys).
B. The routed owner(s), if any: the code fix with tests; module tests after the last edit.
C. If any sbt-built file changed: one `bash scripts/check.sh` run by the last implementing agent, tail pasted.
D. code-reviewer (read-only, one round): R1-R4 met; APPROVE or REQUEST_CHANGES with severity, file:line, failing input
   and owner.
Paste docs/agent-runs/phase-12/prompt.md (command forms, report rules), this file, the repair 02 step A report and the
earlier reports of this session into each prompt.

## Records
Append to docs/agent-runs/phase-14/agent-report.md and review-report.md under "# Window repair 03" with the Edit tool.
Then stop.

## Addendum (2026-11-25 19:05): Neptune bulk load out of memory
Human-run evidence: with Neptune egress fixed, load-graph.sh reached Neptune and processed 1,098,172 node records with
0 parsing, 0 datatype and 0 duplicate errors, then nodes ended LOAD_CANCELLED_DUE_TO_ERRORS with one insert error:
errorCode OUT_OF_MEMORY_ERROR, "Out of memory error. Resume load and try again.", file
.../neptune/nodes/ResearcherMetrics/part-00000.csv, recordNum 0; edges then LOAD_FAILED_BECAUSE_DEPENDENCY_NOT_SATISFIED.
The script hardcodes --mode NEW --fail-on-error --parallelism MEDIUM (scripts/load-graph.sh:263-269); the instance is
db.t4g.medium.
R5. scripts/load-graph.sh: add --parallelism LOW|MEDIUM|HIGH (default LOW, documented as the safe value for the small
    instance) and --mode NEW|RESUME (default NEW; RESUME retries only the failed files of a previous load, as Neptune
    recommends), applied to both the node and edge jobs; keep fail-on-error; --dry-run shows the final loader commands.
    No instance-class change. Validation: bash -n and the --dry-run with AWS_PROFILE=dryrun-noop.
