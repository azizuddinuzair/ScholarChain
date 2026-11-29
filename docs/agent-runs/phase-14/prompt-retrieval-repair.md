# Phase 14 work order: AWS-mode retrieval repair (before window 2)

Human architect: Uzair Azizuddin. Date: 2026-11-28. Source: docs/course-spec.md, Phases 9-10 and 14.
Mode: LIGHTWEIGHT (one review round, one full `sbt check` per implementation step, plain tests).
Cost: $0. Offline only. No AWS CLI or SDK call against a real account, no paid LLM call: tests use fakes.

## Orchestrator procedure
1. Run steps 1-6 strictly in order, one at a time, each delegated in the foreground to the named agent.
   Paste this whole work order, plus the prior step reports each step lists under "Needs", into each subagent
   prompt. No summaries in their place.
2. Unattended run: checkpoints waived. BLOCKED-ON: route to the named owner, then rerun the blocked step in a
   fresh context. Owner `human`: stop and present.
3. Long commands: nohup with a log under target/, bounded waits (timeout 160 tail --pid) with free -h; sbt check
   stops if available + free swap < 1 GiB (BLOCKED-ON human). Never run_in_background, never kill, never sbt clean.
4. After the last step, write docs/agent-runs/phase-14/agent-report-retrieval-repair.md (step reports verbatim,
   in order) and docs/agent-runs/phase-14/review-report-retrieval-repair.md (review verbatim) with the Write
   tool, in every case including BLOCKED-ON, FAILED and REQUEST_CHANGES. Then stop.
5. REQUEST_CHANGES: stop and present; the human writes a repair record.

## Command forms
Allow-listed forms only (sbt, nohup sbt, timeout 160 tail --pid, free -h, ls, grep, head, tail, wc, sha256sum,
git status/diff/log, mkdir -p, bash -n, shellcheck). Simple commands, no `$(...)`, no export.

## Safety rules (carried; violations are recorded incidents)
- Never inspect credential locations (~/.aws, ~/.ssh, key files) or any Terraform state. Never search
  recursively under infra/ or target/; inside infra/ use grep with --include='*.tf' --include='*.md'
  --include='*.sh' only. Never run commands that print environment variables.
- Never read or print API keys. Never run `find /` or list home-directory dot-folders.

## Report rules
FILES CREATED / FILES MODIFIED list every changed file with its full repository-relative path. target/ outputs go
in a separate BUILD OUTPUTS list. Report only commands that actually ran, with observed output tails.

## Fixed inputs and observed facts (AWS window 1, 2026-11-25/26)
- Window evidence: target/retrieval-repair-inputs/ (copied by the human: demo query responses and logs).
- Benchmark requests: modules/rag/src/test/resources/benchmark/benchmark-v1-requests.json (ids a01, d01, p01,
  t01, x01 and others).
- Neptune was loaded with the neptune-load-v2 openCypher files: target/load-v2/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/
  (read the CSV headers and manifest for the exact labels, property names and types; nameKeys is a
  `;`-joined String because the openCypher loader has no array types).
- Vector subset: target/vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot
  (in-process vector store, instructor-approved substitute for S3 Vectors).
- Services ran in AWS mode on ECS; readyz reported all dependencies ok.
- Observed: a01 (ambiguous name) correctly abstained MULTIPLE_CANDIDATES via EXACT_NAME_KEY. Other queries
  abstained EMPTY_EVIDENCE ("a retrieval stage failed"); stages recorded were only planner (102 ms) and resolver
  (8 ms), totalLatencyMs 110; LLM not called. d01 and p01 returned 202 (async). t01 and x01 returned 502.
- Working hypothesis (verify, do not assume): a retrieval stage scheduled after the resolver (metrics/top-N,
  path, community or semantic context) has no working AWS-mode implementation (Neptune adapter method missing,
  throwing, or querying labels/properties that do not match neptune-load-v2), and the failure is swallowed into
  EMPTY_EVIDENCE without the stage name or error class being logged.
- Carried rulings: the LLM never computes graph metrics; every numerical, path or identity claim cites evidence
  IDs; the verifier stays real; LLM/AWS SDK clients never reach the Hadoop classpath; nothing tunable hardcoded
  (values from config/, owned by domain-engineer: BLOCKED-ON domain-engineer if a new key is needed).

## Step 1: rag-engineer (diagnosis and failing tests)
Territory: modules/rag/** (tests only in this step). Needs: none.
1. From the code and the window evidence, trace each of a01, d01, p01, t01 and x01 through the AWS-mode runtime
   composition: which stages the planner schedules, which adapter each stage calls, and where it fails. Give
   file:line for every failure point and say which owner must fix it (storage-engineer, rag-engineer,
   service-engineer).
2. Write failing tests in modules/rag/src/test that reproduce the EMPTY_EVIDENCE path using the AWS-mode
   composition with fakes (a fake Neptune client returning responses shaped like Neptune openCypher HTTPS
   results over the neptune-load-v2 schema). Mark them pending only if the fix belongs to another owner.
Done when: the report lists the root cause per query id with file:line and owner, and the failing tests exist.

## Step 2: storage-engineer (Neptune GraphStore parity and graph-query probe)
Territory: modules/storage/**. Needs: step 1 report.
1. Every GraphStore port method used by any runtime stage has a working Neptune openCypher implementation that
   matches the neptune-load-v2 labels, property names and types exactly (including nameKeys as a `;`-joined
   String). Parameterised queries only; no string-built Cypher from user input.
2. A contract test suite runs the same assertions against the local GraphStore and the Neptune adapter (the
   latter through a recorded-response fake HTTP client), on one small known graph.
3. Errors are typed (timeout, bad query, empty result are distinct) and never swallowed.
4. A GraphQueryProbe: runs each Neptune query once with LIMIT 1 for a given researcher ID and returns per-query
   {name, ok, rows, latencyMs, errorClass} without raw store messages. Unit-tested with the fake.
Done when: step 1's storage-owned failing tests pass, the parity suite passes, and sbt check passes.

## Step 3: rag-engineer (wiring and stage-failure surfacing)
Territory: modules/rag/**, prompts/runtime/**. Needs: steps 1-2 reports.
1. Wire the fixed adapters so every stage the planner can schedule runs in AWS mode.
2. A failed stage is logged with trace ID, stage name and error class, and the abstention response names the
   failed stage (no raw store messages, no secrets). EMPTY_EVIDENCE is used only when retrieval succeeded and
   found nothing; a stage failure gets its own typed reason (retryable where appropriate).
3. With non-empty evidence the synthesis and verifier path is reached (tested with a fake LLM): claims carry
   evidence IDs, and the unsupported-claim test still flags an unsupported claim.
Done when: all step 1 failing tests pass, and sbt check passes.

## Step 4: service-engineer (502s, async jobs, probe endpoint)
Territory: modules/services/**. Needs: steps 1-3 reports.
1. Find why t01 and x01 returned 502 (an unhandled exception, a timeout or a serialization failure?) and fix it:
   every failure maps to a typed error response with trace ID, never a bare 502 from the service.
2. The async path (202 for d01/p01) completes: the job result endpoint returns the finished answer or a typed
   error; test it end to end with fakes.
3. GET /v1/admin/graph-probe?researcherId=... calls GraphQueryProbe; requires the API token (401 without);
   rate-limited like other routes; tested.
Done when: tests for 1-3 pass and sbt check passes.

## Step 5: infra-engineer (script fixes and smoke checks)
Territory: scripts/**, infra/terraform/** (scripts only unless a test needs otherwise). Needs: steps 1-4 reports.
1. archive-evidence.sh line 191: `p: unbound variable` under set -u when metrics are collected. Fix and add a
   bash test or dry-run case.
2. cleanup.sh: (a) the retry must skip buckets that no longer exist (NoSuchBucket is success, not failure);
   (b) empty the logs bucket immediately before each destroy attempt, since ALB and flow logs keep writing until
   the VPC is gone; (c) when Terraform outputs are missing but resources may remain, print the remaining
   `terraform state list` addresses and the manual commands instead of failing with no guidance; (d) after
   destroy, deregister ACTIVE ECS task-definition revisions of the project families (window 1 left old
   revisions ACTIVE); (e) state clearly whether the ECR repositories are destroyed (they were, in window 1).
3. smoke-test.sh: add (a) a call to /v1/admin/graph-probe for a benchmark researcher, failing on any ok=false;
   (b) one known-answer query from the benchmark that must return an answer with at least one evidence ID, failing
   on any abstention.
4. bash -n and shellcheck on every changed script.
Done when: shellcheck clean, dry-run evidence in the report.

## Step 6: code-reviewer (one round)
Needs: all prior reports. Read-only; APPROVE or REQUEST_CHANGES; each finding with severity, file:line, a concrete
failing input, and owner. Check first: (1) Cypher matches the neptune-load-v2 headers exactly; (2) no Cypher built
from user strings; (3) no stage failure is swallowed; (4) the probe endpoint requires the token and leaks no store
messages; (5) the verifier and evidence-ID rules are unchanged; (6) tests would fail if the fix were reverted;
(7) cleanup changes cannot delete anything outside the project's tags or names.

## Out of scope
Terraform resource changes, the emulator suite (Phase 11), evaluation (Phase 16), documentation (Phase 17).

## Acceptance criteria
1. Root cause per query id documented with file:line.
2. AWS-mode composition answers a known-answer query with evidence IDs against the fakes.
3. No bare 502; async jobs complete; the probe endpoint works and is authenticated.
4. Script bugs fixed; smoke-test fails on EMPTY_EVIDENCE for a known-answer query.
5. sbt check passes after the last code edit (tail pasted).
6. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left.
