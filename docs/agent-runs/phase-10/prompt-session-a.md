# Phase 10 Session A work order: constitutional amendment 7

Human architect: Uzair Azizuddin. Date: 2026-11-22. Sources: autograder V1 finding R03 (no DynamoDB or S3 Vectors
delete patterns in guard-dangerous.sh), autograder V1 warning O02 (overlapping writer entries in docs/agents.md),
Phase 9 incident I9 / deferred item D73 (verify-tests-ran.sh blocked a subagent and the orchestrator 9 times in a row,
twice, until Claude Code's own limit), and deferred item D06 (version pins).
Constitutional change: factory-engineer prepares it, code-reviewer reviews it read-only, the human ratifies it in
docs/agent-runs/phase-10/human-gate.md, and it takes effect only after a session restart. This is amendment 7
(amendments 1-6 are recorded in docs/agents.md section 5).
Cost: $0. No sbt run is needed unless a step says so.

## Orchestrator procedure
1. Step 1 factory-engineer, then step 2 code-reviewer, each delegated in the foreground. Paste this whole work order
   into each subagent prompt, and the complete step 1 report into step 2. No summaries in their place.
2. Write docs/agent-runs/phase-10/agent-report.md (heading "# Session A: amendment 7", then the step 1 report
   verbatim) and docs/agent-runs/phase-10/review-report.md (heading "# Session A: amendment 7", then the step 2
   report verbatim) with the Write tool, in every case including BLOCKED-ON, FAILED and REQUEST_CHANGES.
3. Then stop for human ratification. No other agent runs in this session. REQUEST_CHANGES: stop and present; the
   human writes repair-01.md.

## Report rules
FILES CREATED / FILES MODIFIED with full repository-relative paths. Include the complete diff and the observed output
of every validation command.

## Step 1: factory-engineer
Territory: .claude/hooks/** (including .claude/hooks/test-hooks.sh), docs/agents.md, and CLAUDE.md only where it
describes the stop hook's behaviour. Nothing else.

### 1. guard-dangerous.sh: new block patterns (R03)
Block each of these, with an actionable message (what was blocked, why, who may do it and how):
- DynamoDB: aws dynamodb delete-table, delete-backup, delete-item, delete-global-table (if the CLI has it);
  update-table that disables deletion protection (--no-deletion-protection-enabled); update-continuous-backups that
  disables point-in-time recovery; batch-write-item and transact-write-items whose arguments contain DeleteRequest
  or "Delete".
- S3 Vectors: aws s3vectors delete-index, delete-vector-bucket, delete-vectors, delete-vector-bucket-policy.
- Matching must catch the command inside bash -c, sh -c, env and VAR=value prefixes, line continuations, newlines
  and && / ; / || chains, the same way the existing patterns do.
- No false block on read-only commands: aws dynamodb describe-table, list-tables, get-item, query, scan,
  describe-continuous-backups; aws s3vectors list-indexes, list-vector-buckets, query-vectors, get-vectors,
  get-index.
- Verify and report (add only if missing) the existing course-required coverage: S3 bucket deletion and recursive
  S3 deletion, Neptune delete-db-cluster / delete-db-instance, ECR delete-repository, KMS schedule-key-deletion /
  disable-key, EMR terminate-job-flows, terraform apply / destroy, git force push, .env and secret reads. Do not
  weaken or narrow any existing pattern.

### 2. verify-tests-ran.sh: end the stop-hook loop without weakening the gate (D73, human ruling 2026-11-22)
First report, from the code, how the hook decides today that files were edited after the last test run (marker
.claude/.last-test-run, which only sbt markTestRun writes) and how it reads its stdin. Then change it as follows:
- Classify every changed path the hook already detects:
  - "docs-only": files under docs/** and *.md files outside any src/ directory. If every changed path is docs-only,
    allow the stop (exit 0, no message).
  - "code": everything else (modules/**, tests/**, build.sbt, project/**, config/**, prompts/**, docker/**, root
    build dotfiles, and any path not listed as docs-only). Unknown paths count as code (fail-closed).
- Read the stop_hook_active boolean from the hook's stdin JSON (present in Stop and SubagentStop input), parsing it
  the same way the existing hooks parse stdin. Missing or unparseable means false.
- Code changes and a stale or missing marker, stop_hook_active false: block exactly as today (same exit code and
  message, telling the agent to run sbt check).
- Code changes and a stale or missing marker, stop_hook_active true: allow the stop (exit 0) and emit a visible
  warning as JSON on stdout, {"systemMessage": "..."}, saying tests were not verified after the last code edit, and
  that the step report must say so and the reviewer and human gate must record it. Also print the same text on
  stderr.
- A fresh marker: allow as today.
- The hook never writes or refreshes the marker and never reads .env or secrets.
- The test-stop gate stays a floor invariant: the first stop after a code edit without a passing sbt check is still
  blocked. The live demo probe (edit a Scala file, try to stop, see the block) must still work.

### 3. docs/agents.md
- O02: add a short "nested paths" precedence rule: a more specific path entry wins over an enclosing glob
  (project/Versions.scala over project/**, docs/agent-runs/** and docs/agents.md over docs/**,
  evaluation/entity-resolution/** and its gold-labels.csv over evaluation/**), so each file still has exactly one
  writer. No ownership change.
- Record amendment 7 in section 5 (sources above) and add decision 24: the stop-hook rule in item 2 above, including
  the docs-only exemption and the one-block-then-warn behaviour.
- D06 (report only, no edit unless missing): confirm decision 22 (amendment 4) already pins Scala 3.3.x LTS, Spark
  4.1.x and Hadoop 3.4.x to emr-spark-8.1.0, quoting the lines. If it does, D06 needs no change.
- If CLAUDE.md describes the stop hook's behaviour, update that text to match item 2; otherwise leave CLAUDE.md
  untouched and say so.

### 4. Tests and validation
- In .claude/hooks/test-hooks.sh add: one block case per new guard pattern (including one inside bash -c and one
  after an env prefix), one allow case per read-only command listed above, and stop-hook cases: (a) code change,
  stale marker, stop_hook_active false -> blocked; (b) same with true -> exit 0 and the warning text present;
  (c) docs-only change, stale marker -> exit 0 with no warning; (d) fresh marker -> exit 0; (e) unparseable stdin,
  code change, stale marker -> blocked. Existing KNOWN-GAP cases stay as they are.
- Run .claude/hooks/test-hooks.sh, bash -n on every hook, the executable-bit check, a JSON parse of
  .claude/settings.json, and .claude/hooks/validate-agent-files.sh. Paste the observed output.
Done when: all hook tests pass and validation passes.

## Step 2: code-reviewer (one round, read-only)
Needs: the complete step 1 report. Check in this order:
1. Every new guard pattern blocks its probe, including the bash -c and env-prefix forms; no read-only command listed
   above is blocked; no existing pattern was weakened or removed.
2. The stop hook still blocks the first stop after a code edit without a fresh marker; the second stop is allowed
   only with the visible warning; docs-only classification cannot exempt a code path (try modules/x/README.md vs
   modules/x/src/main/scala/A.scala, prompts/runtime/*.md, config/*.conf); unparseable input fails closed.
3. Messages are actionable; the O02 rule and decision 24 change no owner; the D06 claim matches decision 22's text.
4. The diff touches only the step 1 territory.
APPROVE or REQUEST_CHANGES, each finding with severity, file:line, a concrete failing command or input, and owner.

## Acceptance
1. Hook tests pass and validation passes, with observed output in the report.
2. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after one repair.
3. The human ratifies amendment 7 in docs/agent-runs/phase-10/human-gate.md with the commit hash.
4. Claude Code is restarted before Session B. Post-restart probes (human, nothing executes):
   echo 'aws dynamodb delete-table --table-name X' and echo 'aws s3vectors delete-index --index-name X' are blocked.
