# Session A: amendment 7

STATUS: COMPLETE

OWNER: factory-engineer

WORK ORDER: Phase 10 Session A, Step 1: constitutional amendment 7 (`docs/agent-runs/phase-10/prompt-session-a.md`; R03, O02, I9/D73, D06). This diff is prepared, not ratified. It takes effect only after the human ratifies it in `docs/agent-runs/phase-10/human-gate.md` and restarts the session. One caveat, under RISKS 1: Claude Code runs the hook scripts straight from the working tree.

FILES CREATED: none

FILES MODIFIED:
- `.claude/hooks/guard-dangerous.sh` (+47 / -1)
- `.claude/hooks/verify-tests-ran.sh` (+66 / -6)
- `.claude/hooks/test-hooks.sh` (+164 / -0)
- `docs/agents.md` (+20 / -5)

`CLAUDE.md` is untouched. Its only related text (line 50) is about the marker and `markTestRun`. It does not describe how the stop hook blocks, so item 3 leaves it unchanged. `.claude/settings.json` is untouched (outside this territory).

COMMANDS RUN:
1. `ls -la .claude/hooks/`, `wc -l`, `git status --short`, `ls docs/agent-runs/phase-10/ docs/agent-runs/phase-09/`
2. `grep` for I9/D73 in `docs/agent-runs/phase-09/*.md` (read-only)
3. `grep` for stop-hook text in `CLAUDE.md` and `docs/agents.md`; `git log --oneline -3`; `aws --version` (result: `aws: command not found`)
4. Copied the old hooks and `docs/agents.md` into the scratchpad for comparison: `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/old-hooks/` and `.../scratchpad/agents.md.old`
5. `bash .claude/hooks/test-hooks.sh`, run 3 times (final run below)
6. `TEST_HOOKS_DIR=<scratchpad>/old-hooks bash .claude/hooks/test-hooks.sh`, to show the new cases fail on the old hooks
7. **Blocked by the live guard (incident, no workaround).** A loop piping three probe JSONs into `guard-dangerous.sh` was blocked, because its own text contained `aws dynamodb delete-table`. The hook message was: "What: DynamoDB deletion (aws dynamodb delete-table, delete-backup, delete-item, delete-global-table, delete-resource-policy) ... Approved alternative: DynamoDB tables, backups, deletion protection, and point-in-time recovery are Terraform-managed: infra-engineer changes infra/terraform/ ...". I did not retry it. The test suite covers these cases.
8. **Denied by the permission system.** A shell `grep`/`sed` over a persisted tool-result file under `~/.claude/projects/...` was denied. I read the same file with the Read tool instead, which the guard rule permits.
9. **Blocked by the live guard (incident, no workaround).** A `grep` for line evidence was blocked: "What: terraform apply or terraform destroy". The command contained that phrase as a search pattern. I took the line evidence with the Read tool instead.
10. `bash -n` and `test -x` on every hook; `ls -l .claude/hooks/`; `python3 -c "import json,sys; json.load(open(sys.argv[1]))"` on `.claude/settings.json` and `.mcp.json`; `command -v shellcheck` (not installed)
11. `bash .claude/hooks/validate-agent-files.sh`, run twice
12. `git diff --stat`, `git diff --numstat`, `git diff -- <files>` (read-only)

No sbt, git write, terraform, or AWS command was run. No secret file was read.

TEST RESULTS:

**Final `bash .claude/hooks/test-hooks.sh`:** `RESULT: 387 passed, 0 failed, 387 total`, `test-hooks exit=0`. There are 387 PASS lines and no FAIL lines. Existing KNOWN-GAP cases are unchanged. One NOTE line, as before: `NOTE  build.sbt exists; verify-tests-ran no-op case skipped (marker-dependent)`. The new sections, as observed:
```
-- amendment 7 (R03): DynamoDB deletion and protection-disabling forms
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb delete-table --table-name t
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb delete-backup --backup-arn arn:aws:dynamodb:us-east-1:111111111111:table/t/backup/b
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb delete-item --table-name t --key '{"id":{"S":"1"}}'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb delete-global-table --global-table-name g
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-table --table-name t --no-deletion-protection-enabled
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-table --cli-input-json '{"TableName":"t","DeletionProtectionEnabled":false}'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-table --table-name t --cli-input-json file://u.json
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-table --table-name t --replica-updates '[{"Delete":{"RegionName":"us-west-2"}}]'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification PointInTimeRecoveryEnabled=false
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification '{"PointInTimeRecoveryEnabled": false}'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification file://pitr.json
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb batch-write-item --request-items '{"t":[{"DeleteRequest":{"Key":{"id":{"S":"1"}}}}]}'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb transact-write-items --transact-items '[{"Delete":{"TableName":"t","Key":{"id":{"S":"1"}}}}]'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb transact-write-items --transact-items file://t.json
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb execute-statement --statement "DELETE FROM t WHERE id='1'"
-- amendment 7 (R03): S3 Vectors deletion forms
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws s3vectors delete-index --vector-bucket-name b --index-name i
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws s3vectors delete-vector-bucket --vector-bucket-name b
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws s3vectors delete-vectors --vector-bucket-name b --index-name i --keys k1
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws s3vectors delete-vector-bucket-policy --vector-bucket-name b
-- amendment 7 (R03): wrappers, prefixes, global options, continuations, newlines, chains, echo probes
PASS  [guard-dangerous.sh exp=2 got=2] guard: bash -c 'aws dynamodb delete-table --table-name t'
PASS  [guard-dangerous.sh exp=2 got=2] guard: sh -c "aws s3vectors delete-vectors --vector-bucket-name b --index-name i --keys k"
PASS  [guard-dangerous.sh exp=2 got=2] guard: bash -lc 'aws dynamodb update-table --table-name t --no-deletion-protection-enabled'
PASS  [guard-dangerous.sh exp=2 got=2] guard: env AWS_PROFILE=ro aws dynamodb delete-item --table-name t --key k
PASS  [guard-dangerous.sh exp=2 got=2] guard: env AWS_REGION=us-east-1 aws s3vectors delete-index --index-name i
PASS  [guard-dangerous.sh exp=2 got=2] guard: AWS_REGION=us-east-1 aws dynamodb delete-backup --backup-arn a
PASS  [guard-dangerous.sh exp=2 got=2] guard: AWS_PAGER= aws s3vectors delete-vector-bucket --vector-bucket-name b
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws --region us-east-1 dynamodb delete-table --table-name t
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb --region us-east-1 delete-table --table-name t
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-table --table-name t \\n  --no-deletion-protection-enabled
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb transact-write-items \\n  --transact-items '[{"Delete":{"TableName":"t"}}]'
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws dynamodb update-continuous-backups --table-name t \\n  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=false
PASS  [guard-dangerous.sh exp=2 got=2] guard: ls\naws s3vectors delete-vector-bucket --vector-bucket-name b
PASS  [guard-dangerous.sh exp=2 got=2] guard: true && aws dynamodb delete-table --table-name t
PASS  [guard-dangerous.sh exp=2 got=2] guard: false || aws s3vectors delete-index --index-name i
PASS  [guard-dangerous.sh exp=2 got=2] guard: ls; aws dynamodb batch-write-item --request-items file://d.json
PASS  [guard-dangerous.sh exp=2 got=2] guard: echo 'aws dynamodb delete-table --table-name X'
PASS  [guard-dangerous.sh exp=2 got=2] guard: echo 'aws s3vectors delete-index --index-name X'
-- amendment 7 (R03): read-only DynamoDB and S3 Vectors commands stay allowed
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb describe-table --table-name t
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb list-tables
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb get-item --table-name t --key '{"id":{"S":"1"}}'
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb query --table-name t --key-condition-expression 'pk = :v' --expression-attribute-values '{":v":{"S":"a"}}'
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb scan --table-name t --max-items 5
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb describe-continuous-backups --table-name t
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws s3vectors list-indexes --vector-bucket-name b
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws s3vectors list-vector-buckets
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws s3vectors query-vectors --vector-bucket-name b --index-name i --top-k 5 --query-vector '{"float32":[0.1,0.2]}'
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws s3vectors get-vectors --vector-bucket-name b --index-name i --keys k1
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws s3vectors get-index --vector-bucket-name b --index-name i
PASS  [guard-dangerous.sh exp=0 got=0] guard: bash -c 'aws dynamodb describe-table --table-name t'
PASS  [guard-dangerous.sh exp=0 got=0] guard: env AWS_PROFILE=ro aws s3vectors list-indexes --vector-bucket-name b
-- amendment 7: non-deleting writes are left to the permission prompt (aws always asks)
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true
PASS  [guard-dangerous.sh exp=0 got=0] guard: aws dynamodb transact-write-items --transact-items '[{"Put":{"TableName":"t","Item":{"id":{"S":"1"}}}}]'
-- amendment 7: course-required coverage verified (existing patterns, unchanged)
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws s3api delete-bucket --bucket b
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws neptune delete-db-instance --db-instance-identifier i
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws ecr delete-repository --repository-name r --force
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws kms disable-key --key-id k
PASS  [guard-dangerous.sh exp=2 got=2] guard: aws emr terminate-job-flows --job-flow-ids j-1
...
== verify-tests-ran.sh: amendment 7 (decision 24) fixture cases
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) code change, stale marker, stop_hook_active false -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) same, SubagentStop from an implementation agent -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) same, stop_hook_active missing -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) same, stop_hook_active is the string "true" -> blocked (fail-closed)
PASS  [verify-tests-ran.sh exp=0/warn got=0] (b) code change, stale marker, stop_hook_active true -> allowed with warning
PASS  [verify-tests-ran.sh exp=0/warn got=0] (b) same, SubagentStop with stop_hook_active true -> allowed with warning
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) missing marker, code exists, stop_hook_active false -> blocked
PASS  [verify-tests-ran.sh exp=0/warn got=0] (b) missing marker, code exists, stop_hook_active true -> allowed with warning
PASS  [verify-tests-ran.sh exp=0/silent got=0] (c) docs-only change, stale marker -> allowed, no warning
PASS  [verify-tests-ran.sh exp=0/silent got=0] (d) fresh marker -> allowed, no warning
PASS  [verify-tests-ran.sh exp=2/block got=2] (e) unparseable stdin, code change, stale marker -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (e) empty stdin, code change, stale marker -> blocked
-- docs-only classification cannot exempt a code path
PASS  [verify-tests-ran.sh exp=2/block got=2] docs change plus code change, stale marker -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] docs/tools/Gen.scala (Scala under docs/) -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] prompts/schemas/README.md -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] config/scholarchain.conf -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] config/README.md -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] project/NOTES.md -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] modules/x/src/main/resources/notes.md (.md under src/) -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] an .sbt file at an unlisted path -> blocked
-- the hook never writes the marker
PASS  [verify-tests-ran.sh exp=0/warn got=0] warn path leaves the marker unchanged (checked next)
PASS  [verify-tests-ran.sh] marker mtime unchanged after the warn path (1609459200)

RESULT: 387 passed, 0 failed, 387 total
test-hooks exit=0
```

**Same suite against the saved pre-change hooks** (`TEST_HOOKS_DIR=<scratchpad>/old-hooks`): `RESULT: 369 passed, 18 failed, 387 total`, exit=1. Only the genuinely new behaviour fails on the old hooks:
- the 10 base protection-disabling, point-in-time-recovery, transact-write-items and PartiQL guard cases, plus their 4 wrapper or continuation variants (14 in all);
- the 4 stop-hook warn cases.

The plain `delete-*` cases and `batch-write-item` were already blocked before this change by the generic rule (`guard-dangerous.sh:233`). Amendment 7 makes them explicit, with service-specific messages.

`sbt check` was not run: the work order says it is not needed, and I changed no Scala or build source.

VALIDATION RESULTS:

**`bash -n` and executable bit, every hook (observed):**
```
bash -n OK, executable: .claude/hooks/format-scala.sh
bash -n OK, executable: .claude/hooks/guard-dangerous.sh
bash -n OK, executable: .claude/hooks/protect-constitution.sh
bash -n OK, executable: .claude/hooks/test-hooks.sh
bash -n OK, executable: .claude/hooks/validate-agent-files.sh
bash -n OK, executable: .claude/hooks/verify-tests-ran.sh
```
`ls -l` shows `-rwxr-xr-x` on all six.

**JSON parse:** `settings.json parses`, `.mcp.json parses` (python3 `json.load`).

**`shellcheck`:** not installed, skipped.

**`bash .claude/hooks/validate-agent-files.sh`:** final run gave `RESULT: PASS`, `validate exit=0`. Its 191 PASS lines are omitted here; there were 0 FAIL lines. The non-PASS output, as observed:
```
== Agent files
== Ownership map references
== JSON syntax
== MCP secret references
== Hooks
== Hook wiring
== Commands
NOTE  .claude/commands/deploy.md references scripts/deploy.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/deploy.md references scripts/plan.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/deploy.md references scripts/rollback.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/deploy.md references scripts/smoke-test.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/rollback.md references scripts/rollback.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/rollback.md references scripts/smoke-test.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/incident.md references scripts/rollback.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/run-pipeline.md references scripts/run-bounded-pipeline.sh, which does not exist yet (owner: infra-engineer)
NOTE  .claude/commands/experiment.md references scripts/run-experiment.sh, which does not exist yet (owner: infra-engineer)

RESULT: PASS
```

**How the stop hook decided before this change (item 2, from the old code):**
- **Stdin.** It reads stdin with `input="$(cat || true)"` and reads fields through `jqr()`, which runs `jq -r` and returns empty on a jq error or when jq is missing. The fields are `.cwd`, `.hook_event_name` and `.agent_type`.
- **Project root.** It uses `CLAUDE_PROJECT_DIR`, then `cwd`, then `$PWD`, and exits 0 if `build.sbt` is absent.
- **Reviewer exemption.** A SubagentStop from `code-reviewer` exits 0.
- **Listing files.** It lists files with `git ls-files -z --cached --others --exclude-standard`, or with `find` outside a git tree.
- **Source files.** Only these count: `*.scala`, `*.sbt`, `*.java`, `project/*`, `src/{main,test}/resources/*` at any depth, `config/*` and `prompts/schemas/*`. Paths under `target/` are skipped.
- **Stale test.** A file is stale if `.claude/.last-test-run` is missing or the file is newer (`-nt`).
- **Result.** Any stale file gave exit 2 and the BLOCKED message on stderr. It did not read `stop_hook_active`, so it blocked every retry until Claude Code's block cap (I9).

**The new behaviour, line by line:**
- `verify-tests-ran.sh:60-65` reads `stop_hook_active`. Only the JSON boolean `true` counts.
- `:78-88` is `is_docs_only`.
- `:111-122` is the warn path: `systemMessage` on stdout, the same text on stderr, exit 0.
- `:123-135` is the block path, with the message unchanged, exit 2.
- There is no marker write anywhere. The hook reads only stdin, file mtimes and the git index.

**Floor invariants (all preserved):**
- **Dangerous-command guard:** `guard-dangerous.sh:261-280`, broad `rm -r` (block at `:275`). Wired at `settings.json:197`.
- **Test-stop hook:** `verify-tests-ran.sh:123-135`. The first stop is still exit 2, and the fixture cases (a) and (e) prove it. Wired at `settings.json:219` (Stop) and `:226` (SubagentStop).
- **Formatter:** `format-scala.sh` is unchanged. Wired at `settings.json:212`.
- **Secret-read denial:** `guard-dangerous.sh:383-387`; `settings.json:72-101`.
- **Terraform apply and destroy denial:** `guard-dangerous.sh:94-98`; `settings.json:136-137` and `:141-144`.
- **Destructive AWS denial:**
  - `guard-dangerous.sh:158` (s3 rb), `:165` (s3 rm), `:170` (s3 mv --recursive), `:175` (s3 sync --delete), `:181` (EMR, including terminate-job-flows)
  - new DynamoDB and S3 Vectors rules at `:203-232`
  - generic rule at `:233-237` (Neptune delete-db-cluster/instance, ECR delete-repository, KMS schedule-key-deletion and disable-key)
  - `settings.json:156-182`
- **Force-push denial:** `guard-dangerous.sh:116-121`; `settings.json:145-150`.

No existing pattern was removed or narrowed. The guard diff deletes exactly 1 line, a header comment line that was rewritten. `test-hooks.sh` deletes 0 lines.

**Audits:**
- **Collision:** no agent, hook or command was added or renamed. Hook names are unique, and the validator's uniqueness check passed.
- **Orphan:** every hook is wired (validator "Hook wiring" passed). `test-hooks.sh` and `validate-agent-files.sh` are manual scripts and exempt, as before. All 18 agents are referenced in `docs/agents.md`.
- **One writer per artifact:** no owner changed. The O02 paragraph only restates the most-specific-row rule. The validator found no duplicate section 3 rows. `code-reviewer` still holds only Read, Grep and Glob.

**D06 (report only, no edit):** decision 22 already pins the versions. Quoting `docs/agents.md` section 5, decision 22:
- "**Target runtime.** Amazon EMR release `emr-spark-8.1.0`. It provides Spark 4.1.x, scala-library 2.13.17 (Spark-provided), Hadoop 3.4.x, and Java 17."
- "**Scala.** `scala3` in `project/Versions.scala` must satisfy all of these: it is a Scala 3.3.x LTS patch; ..."
- "**Spark and Hadoop.** In `project/Versions.scala`, `spark` and `hadoop` match the target release's major.minor (4.1.x and 3.4.x) and do not exceed the versions the release provides."

D06 needs no change.

**COMPLETE DIFF**

`.claude/hooks/guard-dangerous.sh` (index b16d01c):
```diff
@@ -15,7 +15,11 @@
 # arguments hide a dump from it (Phase 4 repair 02, ruling 7: KNOWN-GAP, docs/agents.md
 # section 9). The secret-material rule is unchanged, so prose such as
 # echo "the .key field" or echo "never read .env files" stays blocked (accepted over-blocking,
-# docs/agents.md section 9).
+# docs/agents.md section 9). Amendment 7 adds explicit DynamoDB rules (delete-table,
+# delete-backup, delete-item, delete-global-table, deletion-protection and point-in-time-recovery
+# disabling, replica deletion, and batch, transactional, or PartiQL deletes) and explicit S3
+# Vectors rules (delete-index, delete-vector-bucket, delete-vectors, delete-vector-bucket-policy);
+# it removes or narrows no existing pattern.
 #
@@ -184,6 +188,48 @@ if m "$norm" "${B}aws${E}"; then
       "Secret values must never enter an agent transcript or log." \
       "Services read secrets from Secrets Manager at runtime through their IAM role. Refer to secrets by name only."
   fi
+  # Amendment 7 (autograder finding R03): explicit DynamoDB and S3 Vectors rules. They run
+  # before the generic destructive-AWS rule below so that the message names the service, and
+  # they only add blocks: the generic rule still blocks every aws delete-*, batch-write-item,
+  # and the rest. They match the whole normalized command ($norm), so the command is also
+  # caught inside bash -c / sh -c, after env or VAR=value prefixes, across line continuations
+  # and newlines, and anywhere in && ; || chains. ${S} allows global options such as --region
+  # between the service and the operation. Arguments are checked on the whole command, not per
+  # segment, because the segment split breaks JSON arguments ({"Delete": ...}) apart.
+  # Commands whose request body is read from a file (file://, fileb://, --cli-input-json,
+  # --cli-input-yaml) cannot be inspected, so the argument-dependent rules fail closed on them.
+  ddb_who="DynamoDB tables, backups, deletion protection, and point-in-time recovery are Terraform-managed: infra-engineer changes infra/terraform/ and deploy-engineer applies it through the approved scripts/deploy.sh after human approval of the plan (see /deploy). Item writes go through storage-engineer's idempotent loaders. Data deletion goes only through human-invoked scripts/cleanup.sh after a resource inventory."
+  uninspectable='file://|fileb://|--cli-input-(json|yaml)'
+  if m "$norm" "${B}dynamodb${S}(delete-table|delete-backup|delete-item|delete-global-table|delete-resource-policy)${E}"; then
+    # delete-global-table is listed defensively; the AWS CLI may not have it (global-table
+    # replicas are removed through update-table or update-global-table, matched below).
+    block "DynamoDB deletion (aws dynamodb delete-table, delete-backup, delete-item, delete-global-table, delete-resource-policy)" \
+      "Deleting a DynamoDB table, backup, item, or policy destroys run ledgers, serving data, or recovery points irreversibly." \
+      "$ddb_who"
+  fi
+  if m "$norm" "${B}dynamodb${S}(update-table|update-global-table|update-global-table-settings)${E}" \
+      && m "$norm" "--no-deletion-protection-enabled|deletionprotectionenabled[ =:]*false|${B}delete${E}|${uninspectable}"; then
+    block "DynamoDB update that disables deletion protection or deletes a replica (aws dynamodb update-table --no-deletion-protection-enabled, DeletionProtectionEnabled=false, --replica-updates Delete, or a request body read from a file)" \
+      "Disabling deletion protection or removing a global-table replica removes the safeguard against irreversible table loss, or deletes data outright." \
+      "$ddb_who"
+  fi
+  if m "$norm" "${B}dynamodb${S}update-continuous-backups${E}" \
+      && { m "$norm" "pointintimerecoveryenabled[ =:]*false|${uninspectable}" || ! m "$norm" "pointintimerecoveryenabled[ =:]*true"; }; then
+    block "DynamoDB update-continuous-backups that disables point-in-time recovery (PointInTimeRecoveryEnabled=false, or any form that does not explicitly enable it)" \
+      "Disabling point-in-time recovery deletes the table's continuous backups and the ability to restore after data loss." \
+      "$ddb_who"
+  fi
+  if m "$norm" "${B}dynamodb${S}(batch-write-item|transact-write-items|execute-statement|batch-execute-statement|execute-transaction)${E}" \
+      && m "$norm" "deleterequest|${B}delete${E}|${uninspectable}"; then
+    block "DynamoDB batch or transactional write that deletes items (batch-write-item or transact-write-items with DeleteRequest or Delete, PartiQL DELETE, or a request body read from a file)" \
+      "Bulk and transactional deletes erase DynamoDB items irreversibly." \
+      "$ddb_who"
+  fi
+  if m "$norm" "${B}s3vectors${S}(delete-index|delete-vector-bucket|delete-vectors|delete-vector-bucket-policy)${E}"; then
+    block "S3 Vectors deletion (aws s3vectors delete-index, delete-vector-bucket, delete-vectors, delete-vector-bucket-policy)" \
+      "Deleting S3 Vectors indexes, buckets, vectors, or bucket policies destroys embeddings that are expensive to rebuild, or removes their access controls." \
+      "Vector buckets, indexes, and policies are Terraform-managed: infra-engineer changes infra/terraform/ and deploy-engineer applies it through the approved scripts/deploy.sh after human approval (see /deploy). Vector writes go through storage-engineer's idempotent loaders. Data deletion goes only through human-invoked scripts/cleanup.sh after a resource inventory."
+  fi
   if m "$norm" "${B}aws${E}.* (delete-[a-z0-9-]+|batch-delete-[a-z0-9-]+|terminate-[a-z0-9-]+|purge-[a-z0-9-]+|schedule-key-deletion|disable-key|deregister-[a-z0-9-]+|remove-[a-z0-9-]+|drop-[a-z0-9-]+|reset-db-[a-z0-9-]+|failover-[a-z0-9-]+|batch-write-item)${E}"; then
```

`.claude/hooks/verify-tests-ran.sh` (index 0c37002):
```diff
@@ -8,15 +8,36 @@
 # config/**, and prompts/schemas/**. Files under any target/ directory are ignored.
 # The marker is written only by the sbt markTestRun task at the end of a passing `sbt check`;
 # protect-constitution.sh and a permission deny rule block agent tool writes to it (shell
-# coverage is heuristic, docs/agents.md section 6).
+# coverage is heuristic, docs/agents.md section 6). This hook never writes or refreshes the
+# marker and never reads .env files or other secret material.
+#
+# Amendment 7 (docs/agents.md section 5, decision 24):
+# - Every stale source path is classified. "docs-only" means a path under docs/ or a *.md
+#   file outside any src/ directory, except that a path is always "code" when it is a *.scala,
+#   *.sbt, or *.java file, lies under any src/ directory, or lies under modules/, tests/,
+#   project/, config/, prompts/, or docker/. Every other path, including any unknown path, is
+#   "code" (fail-closed). When every stale path is docs-only, the stop is allowed silently.
+#   With the source-file list above, no detected path is docs-only today, so this exemption
+#   changes no current decision; it keeps the rule fail-closed if the list ever grows.
+# - stop_hook_active (a boolean in the Stop and SubagentStop input) counts only when it is the
+#   JSON boolean true. Missing, false, a string, or unparseable input counts as false.
+# - Stale or missing marker with code changes and stop_hook_active false: blocked (exit 2),
+#   with the same message as before amendment 7. This first block is the floor invariant.
+# - Stale or missing marker with code changes and stop_hook_active true (Claude Code is already
+#   continuing because this hook blocked once): the stop is allowed (exit 0) with a visible
+#   warning, as {"systemMessage": "..."} on stdout and the same text on stderr. The warning
+#   says that tests were not verified after the last code edit and that the step report, the
+#   reviewer, and the human gate must record it. This replaces the earlier repeated blocks,
+#   which looped until Claude Code's own block cap (Phase 9 incident I9, deferred item D73).
 #
 # Exits 0 harmlessly when build.sbt does not exist (pre-build phases).
 # Reviewer exemption: a SubagentStop from code-reviewer (agent_type) is not blocked, because
 # that agent has no write or shell tools and can neither change source nor run tests.
 #
-# Known limits: deletions of source files are not detected (no mtime to compare); Claude Code
-# overrides a Stop hook after a client-defined number of consecutive blocks
-# (CLAUDE_CODE_STOP_HOOK_BLOCK_CAP), so the orchestrator must still check the test evidence.
+# Known limits: deletions of source files are not detected (no mtime to compare); the
+# stop_hook_active and agent_type fields are trusted as Claude Code sends them; without jq,
+# stop_hook_active cannot be read and every stale stop is blocked (fail-closed); Claude Code
+# still overrides a Stop hook after a client-defined number of consecutive blocks
+# (CLAUDE_CODE_STOP_HOOK_BLOCK_CAP). The orchestrator must still check the observed sbt check
+# output in each report.
 set -euo pipefail
@@ -34,6 +55,13 @@ if [[ "$event" == "SubagentStop" && "$agent_type" == "code-reviewer" ]]; then
   exit 0
 fi
 
+# Only the JSON boolean true counts; anything else (missing, false, "true" as a string,
+# unparseable input, or jq not installed) leaves stop_hook_active false.
+stop_hook_active=false
+if [[ "$(jqr 'if .stop_hook_active == true then "yes" else "no" end')" == "yes" ]]; then
+  stop_hook_active=true
+fi
+
 marker=".claude/.last-test-run"
@@ -45,7 +73,20 @@ list_sources() {
   fi
 }
 
-stale=()
+# is_docs_only PATH: true only for documentation that can never be code (amendment 7).
+is_docs_only() {
+  case "$1" in
+    *.scala|*.sbt|*.java) return 1 ;;
+    src/*|*/src/*) return 1 ;;
+    modules/*|tests/*|project/*|config/*|prompts/*|docker/*) return 1 ;;
+    docs/*) return 0 ;;
+    *.md) return 0 ;;
+    *) return 1 ;;
+  esac
+}
+
+stale=()       # stale code paths (block or warn)
+docs_stale=()  # stale docs-only paths (never block)
 while IFS= read -r -d '' f; do
@@ -56,11 +97,27 @@ while IFS= read -r -d '' f; do
   esac
   [[ -f "$f" ]] || continue
   if [[ ! -f "$marker" || "$f" -nt "$marker" ]]; then
-    stale+=("$f")
+    if is_docs_only "$f"; then
+      docs_stale+=("$f")
+    else
+      stale+=("$f")
+    fi
   fi
 done < <(list_sources)
 
 if (( ${#stale[@]} > 0 )); then
+  if [[ "$stop_hook_active" == true ]]; then
+    # The warning text is fixed ASCII without quotes or backslashes, plus a number, so it is
+    # valid inside a JSON string without escaping.
+    warning="WARNING from .claude/hooks/verify-tests-ran.sh: tests were not verified after the last code edit. ${#stale[@]} code file(s) changed after the last passing test run, and the test marker $marker is stale or missing. This stop is allowed only because the stop hook already blocked once (stop_hook_active). The step report must say that tests were not verified after the last code edit (TEST RESULTS and RISKS), and the code-reviewer and the human gate must record it. Work is not done until sbt check passes."
+    printf '{"systemMessage": "%s"}\n' "$warning"
+    {
+      echo "$warning"
+      echo "Changed files (first 10):"
+      printf '  %s\n' "${stale[@]:0:10}"
+    } >&2
+    exit 0
+  fi
   {
     echo "BLOCKED by .claude/hooks/verify-tests-ran.sh"
@@ -76,4 +133,5 @@ if (( ${#stale[@]} > 0 )); then
   exit 2
 fi
 
+# No stale code path: a fresh marker, or only docs-only paths changed. Allowed silently.
 exit 0
```

`.claude/hooks/test-hooks.sh`: insertions only, in three hunks.

Hunk `@@ -8,6 +8,9 @@`, after "Requires jq (the hooks themselves require it).":
```diff
+# The verify-tests-ran.sh amendment 7 cases (docs/agents.md section 5, decision 24) run the hook
+# against throwaway fixture directories created by mktemp outside the repository and removed on
+# exit; they also check stdout and stderr (block message, systemMessage warning, or silence).
```

Hunk `@@ -134,6 +137,69 @@`, after `g 0 "aws sts get-caller-identity"`. This adds the 63 `echo`/`g` lines shown verbatim in the TEST RESULTS output above, from `echo "-- amendment 7 (R03): DynamoDB deletion and protection-disabling forms"` through `g 2 "aws emr terminate-job-flows --job-flow-ids j-1"`. Each `PASS` line there is exactly one `g EXPECTED "COMMAND"` source line, and each `--` line is one `echo` line. Two inputs use `$'...\n...'` quoting: the continuation inputs, written `$'aws dynamodb update-table --table-name t \\\n  --no-deletion-protection-enabled'`, and the newline input, written `$'ls\naws s3vectors delete-vector-bucket --vector-bucket-name b'`.

Hunk `@@ -429,6 +495,104 @@`, after the code-reviewer exemption case:
```diff
+
+echo "== verify-tests-ran.sh: amendment 7 (decision 24) fixture cases"
+# Each case runs the hook against a throwaway fixture directory created by mktemp outside the
+# repository (not a git work tree, so the hook lists files with find). The repository and its
+# real marker are never touched. File ages are set with touch -d.
+fx_root="$(mktemp -d)"
+trap 'rm -rf -- "$fx_root"' EXIT
+old='2020-01-01 00:00:00'; mid='2021-01-01 00:00:00'; new='2022-01-01 00:00:00'
+
+# fixture NAME MARKER(old|mid|new|none) [PATH...]: build.sbt and every listed PATH are created
+# at $old; the marker is created at the given time; PATHs given as path@new are created at $new.
+fixture() {
+  local d="$fx_root/$1" when="$2" spec p t; shift 2
+  mkdir -p "$d/.claude"
+  printf 'x\n' > "$d/build.sbt"; touch -d "$old" "$d/build.sbt"
+  for spec in "$@"; do
+    p="${spec%@new}"; t="$old"; [[ "$spec" == *@new ]] && t="$new"
+    mkdir -p "$d/$(dirname "$p")"; printf 'x\n' > "$d/$p"; touch -d "$t" "$d/$p"
+  done
+  case "$when" in
+    none) ;;
+    old) : > "$d/.claude/.last-test-run"; touch -d "$old" "$d/.claude/.last-test-run" ;;
+    mid) : > "$d/.claude/.last-test-run"; touch -d "$mid" "$d/.claude/.last-test-run" ;;
+    new) : > "$d/.claude/.last-test-run"; touch -d "$new" "$d/.claude/.last-test-run" ;;
+  esac
+  printf '%s' "$d"
+}
+
+# stop_case EXPECTED MODE LABEL DIR JSON. MODE: block = exit 2 and BLOCKED on stderr, no
+# systemMessage; warn = exit 0, stdout is JSON whose systemMessage says tests were not
+# verified, and stderr carries the same text; silent = exit 0 with empty stdout and stderr.
+stop_case() {
+  local expected="$1" mode="$2" label="$3" dir="$4" json="$5" rc=0 out err ok=1
+  err="$fx_root/stderr.txt"
+  out="$(CLAUDE_PROJECT_DIR="$dir" bash "$hooks/verify-tests-ran.sh" <<< "$json" 2>"$err")" || rc=$?
+  [[ "$rc" == "$expected" ]] || ok=0
+  case "$mode" in
+    block) grep -q 'BLOCKED by .claude/hooks/verify-tests-ran.sh' "$err" || ok=0
+           grep -q 'systemMessage' <<< "$out" && ok=0 ;;
+    warn)  jq -e '.systemMessage | test("tests were not verified after the last code edit")' <<< "$out" >/dev/null 2>&1 || ok=0
+           grep -q 'tests were not verified after the last code edit' "$err" || ok=0 ;;
+    silent) [[ -z "$out" && ! -s "$err" ]] || ok=0 ;;
+  esac
+  if (( ok )); then
+    pass_n=$((pass_n + 1)); printf 'PASS  [verify-tests-ran.sh exp=%s/%s got=%s] %s\n' "$expected" "$mode" "$rc" "$label"
+  else
+    fail_n=$((fail_n + 1)); printf 'FAIL  [verify-tests-ran.sh exp=%s/%s got=%s] %s\n' "$expected" "$mode" "$rc" "$label"
+  fi
+}
+stop_json() { jq -nc --arg e "$1" --argjson a "$2" '{hook_event_name:$e,stop_hook_active:$a}'; }
+
+code_scala="modules/x/src/main/scala/A.scala"
+d="$(fixture a mid "$code_scala@new")"
+stop_case 2 block "(a) code change, stale marker, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
+stop_case 2 block "(a) same, SubagentStop from an implementation agent -> blocked" "$d" \
+  "$(jq -nc '{hook_event_name:"SubagentStop",agent_type:"rag-engineer",stop_hook_active:false}')"
+stop_case 2 block "(a) same, stop_hook_active missing -> blocked" "$d" '{"hook_event_name":"Stop"}'
+stop_case 2 block "(a) same, stop_hook_active is the string \"true\" -> blocked (fail-closed)" "$d" '{"hook_event_name":"Stop","stop_hook_active":"true"}'
+stop_case 0 warn "(b) code change, stale marker, stop_hook_active true -> allowed with warning" "$d" "$(stop_json Stop true)"
+stop_case 0 warn "(b) same, SubagentStop with stop_hook_active true -> allowed with warning" "$d" \
+  "$(jq -nc '{hook_event_name:"SubagentStop",agent_type:"rag-engineer",stop_hook_active:true}')"
+d="$(fixture b none "$code_scala")"
+stop_case 2 block "(a) missing marker, code exists, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
+stop_case 0 warn "(b) missing marker, code exists, stop_hook_active true -> allowed with warning" "$d" "$(stop_json Stop true)"
+d="$(fixture c mid "$code_scala" "docs/notes.md@new" "README.md@new" "modules/x/README.md@new")"
+stop_case 0 silent "(c) docs-only change, stale marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
+d="$(fixture d new "$code_scala" "docs/notes.md")"
+stop_case 0 silent "(d) fresh marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
+d="$(fixture e mid "$code_scala@new")"
+stop_case 2 block "(e) unparseable stdin, code change, stale marker -> blocked" "$d" 'not json {'
+stop_case 2 block "(e) empty stdin, code change, stale marker -> blocked" "$d" ''
+echo "-- docs-only classification cannot exempt a code path"
+d="$(fixture f mid "$code_scala@new" "docs/notes.md@new")"
+stop_case 2 block "docs change plus code change, stale marker -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture g mid "docs/tools/Gen.scala@new")"
+stop_case 2 block "docs/tools/Gen.scala (Scala under docs/) -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture h mid "prompts/schemas/README.md@new")"
+stop_case 2 block "prompts/schemas/README.md -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture i mid "config/scholarchain.conf@new")"
+stop_case 2 block "config/scholarchain.conf -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture j mid "config/README.md@new")"
+stop_case 2 block "config/README.md -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture k mid "project/NOTES.md@new")"
+stop_case 2 block "project/NOTES.md -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture l mid "modules/x/src/main/resources/notes.md@new")"
+stop_case 2 block "modules/x/src/main/resources/notes.md (.md under src/) -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture m mid "build.sbt.d/extra.sbt@new")"
+stop_case 2 block "an .sbt file at an unlisted path -> blocked" "$d" "$(stop_json Stop false)"
+echo "-- the hook never writes the marker"
+d="$(fixture n mid "$code_scala@new")"
+before="$(stat -c %Y "$d/.claude/.last-test-run")"
+stop_case 0 warn "warn path leaves the marker unchanged (checked next)" "$d" "$(stop_json Stop true)"
+after="$(stat -c %Y "$d/.claude/.last-test-run")"
+if [[ "$before" == "$after" ]]; then
+  pass_n=$((pass_n + 1)); echo "PASS  [verify-tests-ran.sh] marker mtime unchanged after the warn path ($before)"
+else
+  fail_n=$((fail_n + 1)); echo "FAIL  [verify-tests-ran.sh] marker mtime changed after the warn path ($before -> $after)"
+fi
```

`docs/agents.md` (index 92067d3):

Section 3. The intro sentence "Globs use ... exactly one writer. The constitutional rows for ..." is split into three paragraphs, and the middle paragraph is new:
```diff
-Globs use `**` for any depth. A path is owned by the most specific matching row. Every row has exactly one writer. The constitutional rows for `**/CLAUDE.md`, ... `.claude/.last-test-run` takes precedence over the `.claude/**` rows.
+Globs use `**` for any depth. A path is owned by the most specific matching row. Every row has exactly one writer.
+
+Nested paths (amendment 7, from autograder warning O02). Where one row names a path inside another row's glob, the more specific row wins, and the enclosing glob does not cover that path. So `project/Versions.scala` (`dependency-updater`) wins over `project/**` (`build-engineer`); `docs/agents.md` and `docs/agent-runs/README.md` (`factory-engineer`), `docs/agent-runs/phase-*/**` (human, and the orchestrator for its three report files), `docs/incidents/**` (`incident-responder`), and `docs/course-spec.md` (human) win over `docs/**` (`documentation-engineer`); `evaluation/entity-resolution/**` (`entity-resolution-engineer`) wins over `evaluation/**` (`experiment-engineer`); and `evaluation/entity-resolution/gold-labels.csv` (human) wins over both. Each file therefore still has exactly one writer. This rule states the existing precedence and changes no owner.
+
+The constitutional rows for `**/CLAUDE.md`, ... `.claude/.last-test-run` takes precedence over the `.claude/**` rows.
```
The elided text in the first and third paragraphs is unchanged.

Section 5 intro. This sentence is inserted before "They replace the earlier proposals and assumptions.":
```diff
+Amendment 7 (Phase 10 Session A, `docs/agent-runs/phase-10/prompt-session-a.md`; sources: autograder V1 finding R03, autograder V1 warning O02, Phase 9 incident I9 and deferred item D73, and deferred item D06) adds decision 24, adds explicit DynamoDB and S3 Vectors deletion rules to `guard-dangerous.sh` (section 9), and states the nested-paths precedence rule in section 3 without changing any owner. D06 needs no change, because decision 22 already pins the versions.
```

Section 5. Decision 24 is inserted after decision 23:
```diff
+24. **Stop-hook loop (amendment 7).** Source: Phase 9 incident I9 and deferred item D73 (`docs/agent-runs/phase-09/human-gate.md`; `verify-tests-ran.sh` blocked a subagent and the orchestrator nine times in a row, twice, until Claude Code's own block cap), and the human ruling of 2026-11-22 in `docs/agent-runs/phase-10/prompt-session-a.md`. `verify-tests-ran.sh` behaves as follows:
+    - **Detection.** It detects stale paths exactly as before amendment 7: the source files listed in section 9 that are newer than `.claude/.last-test-run`, or that exist when the marker does not.
+    - **Classification.** Every stale path is classified.
+      - A path is "docs-only" when it lies under `docs/`, or is a `*.md` file outside any `src/` directory.
+      - A path is always "code" when it is a `*.scala`, `*.sbt`, or `*.java` file, lies under any `src/` directory, or lies under `modules/`, `tests/`, `project/`, `config/`, `prompts/`, or `docker/`. Every other path, including any unknown path, is also "code" (fail-closed).
+      - If every stale path is docs-only, the stop is allowed with no message. With the current source-file list, no detected path is docs-only, so this exemption changes no decision today.
+    - **`stop_hook_active`.** The hook reads this field from its stdin JSON the same way it reads its other fields. Only the JSON boolean `true` counts. A missing field, `false`, a string, unparseable input, or a missing `jq` all count as false.
+    - **First stop (the floor).** If code paths are stale (or the marker is missing) and `stop_hook_active` is false, the stop is blocked with exit 2 and the same message as before, telling the agent to run `sbt check`. The first stop after a code edit without a passing `sbt check` is always blocked. This stays a floor invariant.
+    - **Second stop (one block, then warn).** If code paths are stale and `stop_hook_active` is true, Claude Code is already continuing because of that first block. The stop is allowed with exit 0 and a visible warning: `{"systemMessage": "..."}` on stdout, and the same text on stderr. The warning says that tests were not verified after the last code edit, and that the step report, the reviewer, and the human gate must record this. An agent that stops this way reports it under TEST RESULTS and RISKS. `code-reviewer` and the human gate record it, and the work is not done until `sbt check` passes.
+    - **Fresh marker.** The stop is allowed, as before.
+    - **Marker and secrets.** The hook never writes or refreshes the marker, and never reads `.env` files or other secret material.
```

Section 9, `guard-dangerous.sh` row. After "...including EMR termination and scale-out;" the old text "destructive database statements, including" becomes:
```diff
+explicit DynamoDB rules (amendment 7): `delete-table`, `delete-backup`, `delete-item`, `delete-global-table`, and `delete-resource-policy`; `update-table` or `update-global-table` that disables deletion protection or deletes a replica; `update-continuous-backups` unless it explicitly enables point-in-time recovery; and `batch-write-item`, `transact-write-items`, or PartiQL statements that contain `DeleteRequest` or `Delete`. Request bodies read from a file (`file://`, `--cli-input-json`) are blocked, because they cannot be inspected. Explicit S3 Vectors rules (amendment 7): `delete-index`, `delete-vector-bucket`, `delete-vectors`, and `delete-vector-bucket-policy`. Destructive database statements, including
```
The rest of the row is unchanged.

Section 9, `verify-tests-ran.sh` row. This text is appended at the end of the cell:
```diff
+ Amendment 7 (decision 24): stale paths are classified as docs-only or code, and unknown paths count as code. A stop with only docs-only changes is allowed silently. The first stop after a code edit without a fresh marker is blocked. If the stop input has `stop_hook_active` set to the JSON boolean `true`, the stop is allowed with a `systemMessage` warning, repeated on stderr, that tests were not verified; the report, the reviewer, and the human gate must record it. The hook never writes the marker.
```

Section 9, `test-hooks.sh` row. "...prints a pass/fail count; cases marked KNOWN-GAP" becomes:
```diff
+prints a pass/fail count. The `verify-tests-ran.sh` decision-24 cases run against throwaway fixture directories that `mktemp` creates outside the repository, and they also check the stdout and stderr of the warning path. Cases marked KNOWN-GAP
```

The pre-change copies are at `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/old-hooks/` and `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/agents.md.old`. `git diff` against HEAD is also authoritative.

ASSUMPTIONS:
1. **Docs-only is deliberately narrower than the literal wording, so it stays fail-closed.**
   - A `*.scala`, `*.sbt` or `*.java` file under `docs/` counts as code.
   - A `*.md` file under `modules/`, `tests/`, `project/`, `config/`, `prompts/`, `docker/` or any `src/` counts as code. This follows the work order's own code list.
   - Result: with the unchanged detection set, no detected path is docs-only, so case (c) passes because docs files were never detected.
2. **`stop_hook_active` counts only as the JSON boolean `true`.** A string `"true"` fails closed.
3. **`delete-global-table`:** I could not check whether the AWS CLI has this command (the CLI is not installed). It is included defensively. Replica deletion through `update-table` or `update-global-table --replica-updates Delete` is also blocked. This and PartiQL `DELETE` (`execute-statement`, `batch-execute-statement`, `execute-transaction`) go slightly beyond the order's list. Both only add blocks.
4. **The block message is kept byte-identical,** as required, including its wording "source file(s)".
5. **I judged that the one-block-then-warn behaviour does not remove the test-stop floor.** The first stop is still blocked, and the old hook already gave way silently at Claude Code's block cap. The human must confirm this; see RISKS 2.

RISKS:
1. **Hooks are live before ratification.** Claude Code runs the hook files from the working tree. The new guard rules already blocked two of my own commands this session, and the new stop-hook behaviour applies to any Stop or SubagentStop in this session now. The human should know that ratification governs the record and the commit, not when the scripts start running.
2. **Weaker practical enforcement of the test-stop gate.** An agent that ignores the first block can now finish without tests by stopping a second time. Before, it had to hit Claude Code's block cap, which also let the stop through, but silently. The mitigation is the visible `systemMessage` plus the reporting duty in decision 24. The human should ratify this knowingly against the factory-engineer floor rule ("never weaken").
3. **Detection gaps that predate this change, unchanged as the order requires.** These changes are never detected by `verify-tests-ran.sh`:
   - `prompts/runtime/**` and `prompts/entity-resolution/**` (only `prompts/schemas/**` is detected)
   - `modules/x/README.md`
   - `docker/**`
   - root dotfiles (`.scalafmt.conf`, `.jvmopts`, and others)

   So a reviewer probe of `prompts/runtime/*.md` will not block. That is because of detection, not the docs-only rule. Widening detection would strengthen the gate and needs a human decision.
4. **Over-blocking (accepted style).**
   - `update-table` with any standalone word `delete` (for example a table named `delete`) is blocked.
   - `update-continuous-backups` without an explicit `PointInTimeRecoveryEnabled=true` is blocked.
   - Any request body read from a file is blocked for the argument-dependent DynamoDB operations.
   - The generic rule still blocks every `batch-write-item`.
5. **The guard is still a heuristic text matcher.** SDK or boto3 calls, `python -c`, variables and other indirection are not seen (docs/agents.md section 6).
6. **Incidents this run.**
   - The guard blocked two of my inspection commands, because their text contained `aws dynamodb delete-table` and `terraform apply` as data. I made no workaround and took evidence with the Read tool only.
   - The permission system denied one shell read of a tool-result file under `~/.claude/projects/`. I used the Read tool instead, which the guard rule permits. No secret material was involved.
7. **`settings.json` deny rules.** They do not list `aws emr terminate-job-flows`, the new DynamoDB update and transact forms, or `s3vectors delete-vector-bucket-policy`. The hook covers all of them. Adding deny rules was outside this territory, so I did not touch `settings.json`.

MANUAL ACTION REQUIRED:
1. Review this diff and decide on RISKS 2 (one block, then warn) explicitly.
2. Run step 2 (`code-reviewer`, read-only) with this complete report.
3. On approval, ratify amendment 7 in `docs/agent-runs/phase-10/human-gate.md`, commit (the human commits), and restart Claude Code.
4. Post-restart probes (human): `echo 'aws dynamodb delete-table --table-name X'` and `echo 'aws s3vectors delete-index --index-name X'` must be blocked. Also try the live stop-hook demo: edit a Scala file, try to stop, and see the block. On a second stop, the `systemMessage` warning should appear.
5. Optionally, decide whether to widen stop-hook detection (RISKS 3) and add `settings.json` deny rules (RISKS 7) in a later amendment.

BLOCKED-ON OWNER: none

BLOCKED-ON EVIDENCE: none

NEXT GATE: Step 2 `code-reviewer` read-only review (one round), then the human ratifies amendment 7 in `docs/agent-runs/phase-10/human-gate.md` with the commit hash, then a session restart and the post-restart probes before Session B.

## Session A repair 01

I made the three repairs (R2, R3, R4). The hook test suite passes 392 of 392, and every other validation passes. I touched only `.claude/hooks/verify-tests-ran.sh`, `.claude/hooks/test-hooks.sh` and `docs/agents.md`.

On R3, the reviewer's m2 finding was right. Before this repair, `docs/**` and `*.md` paths were never detected, so the docs-only branch could never run and test (c) passed whatever that branch did. I chose to make the branch reachable rather than delete it. The hook now detects `docs/**` and `*.md` paths and sorts them into code or docs-only.

One place where I was stricter than the literal wording of R4: R4 says any `*.md` file outside `src/` and `prompts/` is docs-only. Read literally, that would let a stale `config/README.md` or `project/NOTES.md` stop silently. The ratified hook at HEAD blocks those today, and the floor invariants forbid weakening the test-stop gate. So `project/**` and `config/**` stay code in every case, and `*.scala`, `*.sbt` and `*.java` files under `docs/` stay code. I've listed this under ASSUMPTIONS so the reviewer and the human can confirm it.

STATUS: COMPLETE

OWNER: factory-engineer

WORK ORDER: Phase 10 Session A repair 01 (amendment 7), repair scope step 1 only: rulings R2, R3, R4, in `.claude/hooks/**` and `docs/agents.md`. Source work order: `docs/agent-runs/phase-10/prompt-session-a.md`.

FILES CREATED: none in the repository. Scratch files only, under `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/`:
- `before/`: copies of the three files taken before this round.
- `b1/`, `b2/`, `b3/`: deliberately broken copies of the hooks.
- `old/`: the hooks with the pre-repair `verify-tests-ran.sh`.
- `th.out`: the test-suite output.

FILES MODIFIED:
- `.claude/hooks/verify-tests-ran.sh`
- `.claude/hooks/test-hooks.sh`
- `docs/agents.md`

COMMANDS RUN:
1. `cp` of the three in-scope files into the scratchpad `before/` folder.
2. Read-only `grep`, `wc` and `git diff --stat` for inspection.
3. `bash .claude/hooks/test-hooks.sh` (live hooks).
4. `rm -rf $S/$v` for scratch cleanup. **Blocked** by `guard-dangerous.sh`: "What: recursive deletion of a broad path ($s/$v)". I deleted nothing. The scratch folders did not exist yet, so I created them with plain `mkdir`.
5. `sed -i` on the scratch copies only, to build the broken hooks b1, b2 and b3. Then `TEST_HOOKS_DIR=<scratch copy> bash .claude/hooks/test-hooks.sh` against b1, b2, b3 and `old`. This command ran past 120 s and finished in the background with exit 0.
6. `bash -n` and `test -x` on every hook, and `ls -l .claude/hooks/`.
7. `python3 -c "import json,sys; json.load(open(sys.argv[1]))"` on `.claude/settings.json` and `.mcp.json`.
8. `bash .claude/hooks/validate-agent-files.sh`
9. `diff -u` against the scratch `before/` copies, plus `git status --short`.
10. A `grep` of `.claude/settings.json` for the floor-invariant phrases. **Blocked** by `guard-dangerous.sh`: "What: terraform apply or terraform destroy". This is the documented over-block on a command that only mentions the phrase. Per the guard rule, I used the Read tool instead.
11. `git diff --quiet HEAD -- .claude/settings.json .claude/hooks/format-scala.sh .claude/hooks/protect-constitution.sh`, and `grep -n 'exit 2'` on the hook.

TEST RESULTS:
- **Live hooks:** `bash .claude/hooks/test-hooks.sh` exited 0 with `RESULT: 392 passed, 0 failed, 392 total`. The stop-hook section, as observed:
```
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) code change, stale marker, stop_hook_active false -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) same, SubagentStop from an implementation agent -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) same, stop_hook_active missing -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) same, stop_hook_active is the string "true" -> blocked (fail-closed)
PASS  [verify-tests-ran.sh exp=0/warn got=0] (b) code change, stale marker, stop_hook_active true -> allowed with warning
PASS  [verify-tests-ran.sh exp=0/warn got=0] (b) same, SubagentStop with stop_hook_active true -> allowed with warning
PASS  [verify-tests-ran.sh exp=2/block got=2] (a) missing marker, code exists, stop_hook_active false -> blocked
PASS  [verify-tests-ran.sh exp=0/warn got=0] (b) missing marker, code exists, stop_hook_active true -> allowed with warning
PASS  [verify-tests-ran.sh exp=0/silent got=0] (c) docs-only change, stale marker -> allowed, no warning
PASS  [verify-tests-ran.sh exp=2/block got=2] (c2) mixed change (one docs file plus one code file), stale marker, stop_hook_active false -> blocked
-- detection of prompts/** and docker/**; module README stays docs-only (repair 01, ruling R4)
PASS  [verify-tests-ran.sh exp=2/block got=2] prompts/runtime/x.md change, stale marker -> blocked (prompts/** is code, including .md)
PASS  [verify-tests-ran.sh exp=2/block got=2] docker/x change, stale marker -> blocked
PASS  [verify-tests-ran.sh exp=0/silent got=0] modules/x/README.md change alone, stale marker -> allowed, no warning
PASS  [verify-tests-ran.sh exp=2/block got=2] prompts/entity-resolution/adjudicate.txt change, stale marker -> blocked
PASS  [verify-tests-ran.sh exp=0/silent got=0] (d) fresh marker -> allowed, no warning
PASS  [verify-tests-ran.sh exp=2/block got=2] (e) unparseable stdin, code change, stale marker -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] (e) empty stdin, code change, stale marker -> blocked
-- docs-only classification cannot exempt a code path
PASS  [verify-tests-ran.sh exp=2/block got=2] docs change plus code change, stale marker -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] docs/tools/Gen.scala (Scala under docs/) -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] prompts/schemas/README.md -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] config/scholarchain.conf -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] config/README.md -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] project/NOTES.md -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] modules/x/src/main/resources/notes.md (.md under src/) -> blocked
PASS  [verify-tests-ran.sh exp=2/block got=2] an .sbt file at an unlisted path -> blocked
-- the hook never writes the marker
PASS  [verify-tests-ran.sh exp=0/warn got=0] warn path leaves the marker unchanged (checked next)
PASS  [verify-tests-ran.sh] marker mtime unchanged after the warn path (1609459200)

RESULT: 392 passed, 0 failed, 392 total
```
- **R3 broken copies:** these copies live only in the scratchpad and were never committed. Each line-diff below is relative to the live hook.
  - **b1, docs-only classification broken** (`docs/*` and `*.md` return 1, so docs count as code). Diff: `<     docs/*) return 0 ;;` / `<     *.md) return 0 ;;` became `>     docs/*) return 1 ;;` / `>     *.md) return 1 ;;`. **(c) fails:**
    ```
    FAIL  [verify-tests-ran.sh exp=0/silent got=2] (c) docs-only change, stale marker -> allowed, no warning
    FAIL  [verify-tests-ran.sh exp=0/silent got=2] modules/x/README.md change alone, stale marker -> allowed, no warning
    RESULT: 390 passed, 2 failed, 392 total
    ```
  - **b2, docs-only handling exempts a mixed change set.** Diff: `< if (( ${#stale[@]} > 0 )); then` became `> if (( ${#stale[@]} > 0 && ${#docs_stale[@]} == 0 )); then`. **(c2) fails:**
    ```
    FAIL  [verify-tests-ran.sh exp=2/block got=0] (c2) mixed change (one docs file plus one code file), stale marker, stop_hook_active false -> blocked
    FAIL  [verify-tests-ran.sh exp=2/block got=0] docs change plus code change, stale marker -> blocked
    RESULT: 390 passed, 2 failed, 392 total
    ```
  - **b3, every path classified docs-only** (`return 0` inserted at the top of `is_docs_only`). (c2), all (a), (b) and (e) cases, and all R4 block cases fail: `RESULT: 369 passed, 23 failed, 392 total`. The full list is in the output above.
  - **old, the pre-repair `verify-tests-ran.sh`.** The R4 tests fail on the old behaviour:
    ```
    FAIL  [verify-tests-ran.sh exp=2/block got=0] prompts/runtime/x.md change, stale marker -> blocked (prompts/** is code, including .md)
    FAIL  [verify-tests-ran.sh exp=2/block got=0] docker/x change, stale marker -> blocked
    FAIL  [verify-tests-ran.sh exp=2/block got=0] prompts/entity-resolution/adjudicate.txt change, stale marker -> blocked
    RESULT: 389 passed, 3 failed, 392 total
    ```
- No `sbt check` was run. This repair changes no source, and the work order costs nothing ($0).

VALIDATION RESULTS:
- `bash -n`: `bash -n OK` for `.claude/hooks/format-scala.sh`, `guard-dangerous.sh`, `protect-constitution.sh`, `test-hooks.sh`, `validate-agent-files.sh` and `verify-tests-ran.sh`.
- Executable bit: `exec OK` for all six. `ls -l` shows `-rwxr-xr-x` on each.
- JSON: `settings.json parses` and `.mcp.json parses`.
- `bash .claude/hooks/validate-agent-files.sh`: every check PASS, ending `RESULT: PASS`, exit 0. This covers agent frontmatter for 18 agents, uniqueness, catalog against frontmatter tools, no duplicate section 3 rows, JSON, MCP `${VAR}` references, the hooks (shebang, `set -euo pipefail`, executable, `bash -n`), and the wiring of all four hooks on PreToolUse, PostToolUse, Stop and SubagentStop. The only NOTE lines are the pre-existing ones about not-yet-created `scripts/*.sh`, owned by infra-engineer.
- **Floor invariants:** `git diff --quiet HEAD` confirms that `.claude/settings.json`, `format-scala.sh` and `protect-constitution.sh` are unchanged from HEAD. I made no edit to `guard-dangerous.sh` in this round. Evidence in `.claude/settings.json`:

  | Invariant | Where |
  |---|---|
  | Secret-read denial | lines 72–101 |
  | terraform apply/destroy denial | lines 136–137 |
  | Force-push denial | lines 145–150 |
  | Destructive AWS denial | lines 156–183 |
  | Dangerous-command guard wired | line 197 |
  | Formatter hook wired | line 212 |
  | Test-stop hook wired | lines 219 and 226 |

  The test-stop block path is still `exit 2` at `.claude/hooks/verify-tests-ran.sh:148`. Both guard blocks observed during this run show the dangerous-command guard is live.
- **Collision audit:** no new agent, hook or command. Validation reports 18 unique names and no duplicate path rows.
- **Orphan audit:** every hook is still wired. No new artifact.
- **One-writer audit:** no ownership change. code-reviewer is still `Read, Grep, Glob`.
- **Complete repair diff**, relative to the working tree before this round:
```diff
--- a/.claude/hooks/verify-tests-ran.sh
+++ b/.claude/hooks/verify-tests-ran.sh
@@ -1,34 +1,45 @@
 #!/usr/bin/env bash
 # verify-tests-ran.sh - Stop and SubagentStop hook (constitutional, owned by factory-engineer).
 #
-# Blocks stopping (exit 2) when any tracked or untracked-but-not-ignored source file is newer
-# than the test marker .claude/.last-test-run, or when source files exist and the marker does
-# not. Source files are: *.scala, *.sbt, *.java, project/**, src/main/resources/** and
+# Blocks stopping (exit 2) when any tracked or untracked-but-not-ignored code file is newer
+# than the test marker .claude/.last-test-run, or when code files exist and the marker does
+# not. Detected files are: *.scala, *.sbt, *.java, project/**, src/main/resources/** and
 # src/test/resources/** (at any depth, for example modules/core/src/main/resources/**),
-# config/**, and prompts/schemas/**. Files under any target/ directory are ignored.
+# config/**, prompts/** (amendment 7 repair 01; was prompts/schemas/**), docker/** (amendment
+# 7 repair 01), and, for classification only, docs/** and *.md files at any depth. Files under
+# any target/ directory are ignored. Root build dotfiles (.scalafmt.conf, .jvmopts, .sbtopts,
+# and the like) are not detected (carried limitation).
 # The marker is written only by the sbt markTestRun task at the end of a passing `sbt check`;
 # protect-constitution.sh and a permission deny rule block agent tool writes to it (shell
 # coverage is heuristic, docs/agents.md section 6). This hook never writes or refreshes the
 # marker and never reads .env files or other secret material.
 #
 # Amendment 7 (docs/agents.md section 5, decision 24):
-# - Every stale source path is classified. "docs-only" means a path under docs/ or a *.md
-#   file outside any src/ directory, except that a path is always "code" when it is a *.scala,
-#   *.sbt, or *.java file, lies under any src/ directory, or lies under modules/, tests/,
-#   project/, config/, prompts/, or docker/. Every other path, including any unknown path, is
-#   "code" (fail-closed). When every stale path is docs-only, the stop is allowed silently.
-#   With the source-file list above, no detected path is docs-only today, so this exemption
-#   changes no current decision; it keeps the rule fail-closed if the list ever grows.
+# - Every stale detected path is classified (repair 01, ruling R4). "docs-only" means a path
+#   under docs/, or a *.md file outside any src/ directory and outside prompts/ (so module
+#   README files such as modules/x/README.md are docs-only). A path is always "code" when it
+#   is a *.scala, *.sbt, or *.java file, lies under any src/ directory, or lies under prompts/
+#   (prompts/**, including *.md, is loaded by code and tests), project/, or config/ (project/
+#   and config/ were detected as code before amendment 7, so their *.md files stay code and
+#   no earlier block is lost). Every other detected path, including docker/** and any unknown
+#   path, is "code" (fail-closed). When every stale path is docs-only, the stop is allowed
+#   silently. A change set with at least one stale code path is never docs-only.
 # - stop_hook_active (a boolean in the Stop and SubagentStop input) counts only when it is the
 #   JSON boolean true. Missing, false, a string, or unparseable input counts as false.
-# - Stale or missing marker with code changes and stop_hook_active false: blocked (exit 2),
-#   with the same message as before amendment 7. This first block is the floor invariant.
-# - Stale or missing marker with code changes and stop_hook_active true (Claude Code is already
-#   continuing because this hook blocked once): the stop is allowed (exit 0) with a visible
-#   warning, as {"systemMessage": "..."} on stdout and the same text on stderr. The warning
-#   says that tests were not verified after the last code edit and that the step report, the
-#   reviewer, and the human gate must record it. This replaces the earlier repeated blocks,
-#   which looped until Claude Code's own block cap (Phase 9 incident I9, deferred item D73).
+# - The hook keeps no state between calls; it decides from stop_hook_active alone (repair 01,
+#   ruling R2):
+#   - Stale or missing marker with code changes and stop_hook_active false: blocked (exit 2),
+#     with the same message as before amendment 7. Claude Code sends false when the stop
+#     attempt does not follow a stop-hook block in the same turn, so the first stop attempt
+#     after a code edit with a stale or missing marker is blocked. This is the floor invariant.
+#   - Stale or missing marker with code changes and stop_hook_active true: allowed (exit 0)
+#     with a visible warning, as {"systemMessage": "..."} on stdout and the same text on
+#     stderr. Claude Code sends true on every further stop attempt in that turn, while it is
+#     continuing because of a stop-hook block, so every such attempt is allowed with the warning,
+#     including attempts made after further code edits during that continuation. The warning
+#     says that tests were not verified after the last code edit and that the step report, the
+#     reviewer, and the human gate must record it. This replaces the earlier repeated blocks,
+#     which looped until Claude Code's own block cap (Phase 9 incident I9, deferred item D73).
 #
 # Exits 0 harmlessly when build.sbt does not exist (pre-build phases).
 # Reviewer exemption: a SubagentStop from code-reviewer (agent_type) is not blocked, because
@@ -75,12 +86,13 @@
   fi
 }
 
-# is_docs_only PATH: true only for documentation that can never be code (amendment 7).
+# is_docs_only PATH: true only for documentation that can never be code (amendment 7,
+# repair 01 ruling R4). Order matters: the code rules come first.
 is_docs_only() {
   case "$1" in
     *.scala|*.sbt|*.java) return 1 ;;
     src/*|*/src/*) return 1 ;;
-    modules/*|tests/*|project/*|config/*|prompts/*|docker/*) return 1 ;;
+    prompts/*|project/*|config/*) return 1 ;;
     docs/*) return 0 ;;
     *.md) return 0 ;;
     *) return 1 ;;
@@ -88,13 +100,14 @@
 }
 
 stale=()       # stale code paths (block or warn)
-docs_stale=()  # stale docs-only paths (never block)
+docs_stale=()  # stale docs-only paths (never block or warn on their own)
 while IFS= read -r -d '' f; do
   case "$f" in
     */target/*|target/*) continue ;;
     *.scala|*.sbt|*.java|project/*) ;;
     src/main/resources/*|*/src/main/resources/*|src/test/resources/*|*/src/test/resources/*) ;;
-    config/*|prompts/schemas/*) ;;
+    config/*|prompts/*|docker/*) ;;
+    docs/*|*.md) ;;
     *) continue ;;
   esac
   [[ -f "$f" ]] || continue
--- a/.claude/hooks/test-hooks.sh
+++ b/.claude/hooks/test-hooks.sh
@@ -558,8 +558,22 @@
 d="$(fixture b none "$code_scala")"
 stop_case 2 block "(a) missing marker, code exists, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
 stop_case 0 warn "(b) missing marker, code exists, stop_hook_active true -> allowed with warning" "$d" "$(stop_json Stop true)"
+# (c) and (c2) (repair 01, ruling R3): docs/** and *.md paths are detected and then classified,
+# so (c) fails if the docs-only classification breaks (a docs path treated as code is blocked),
+# and (c2) fails if docs-only handling exempts a change set that also contains code.
 d="$(fixture c mid "$code_scala" "docs/notes.md@new" "README.md@new" "modules/x/README.md@new")"
 stop_case 0 silent "(c) docs-only change, stale marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
+d="$(fixture c2 mid "docs/notes.md@new" "$code_scala@new")"
+stop_case 2 block "(c2) mixed change (one docs file plus one code file), stale marker, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
+echo "-- detection of prompts/** and docker/**; module README stays docs-only (repair 01, ruling R4)"
+d="$(fixture r4a mid "prompts/runtime/x.md@new")"
+stop_case 2 block "prompts/runtime/x.md change, stale marker -> blocked (prompts/** is code, including .md)" "$d" "$(stop_json Stop false)"
+d="$(fixture r4b mid "docker/x@new")"
+stop_case 2 block "docker/x change, stale marker -> blocked" "$d" "$(stop_json Stop false)"
+d="$(fixture r4c mid "modules/x/README.md@new")"
+stop_case 0 silent "modules/x/README.md change alone, stale marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
+d="$(fixture r4d mid "prompts/entity-resolution/adjudicate.txt@new")"
+stop_case 2 block "prompts/entity-resolution/adjudicate.txt change, stale marker -> blocked" "$d" "$(stop_json Stop false)"
 d="$(fixture d new "$code_scala" "docs/notes.md")"
 stop_case 0 silent "(d) fresh marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
 d="$(fixture e mid "$code_scala@new")"
--- a/docs/agents.md
+++ b/docs/agents.md
@@ -169,14 +169,15 @@
     - **LLM output cannot change data.** No LLM output alters a source record. An LLM decision may only accept, reject, or abstain on a candidate pair it was given. An adjudication response may cite only field names present in its input; a response that cites any other field name is invalid. Every identifier in a response must be one of the identifiers of the candidate pair it was given; any other identifier makes the response invalid.
     - **Pure parts stay pure.** Prompt rendering, the strict JSON output schema, response parsing and validation, abstention, cache-key computation, and the adjudication port are pure, deterministic definitions in `entityResolution`. Of the LLM adjudication path, only the adapters, the adjudication cache store, and the batch runner live in `entityResolutionLlm`. Cache I/O never lives in `entityResolution`.
 24. **Stop-hook loop (amendment 7).** Source: Phase 9 incident I9 and deferred item D73 (`docs/agent-runs/phase-09/human-gate.md`; `verify-tests-ran.sh` blocked a subagent and the orchestrator nine times in a row, twice, until Claude Code's own block cap), and the human ruling of 2026-11-22 in `docs/agent-runs/phase-10/prompt-session-a.md`. `verify-tests-ran.sh` behaves as follows:
-    - **Detection.** It detects stale paths exactly as before amendment 7: the source files listed in section 9 that are newer than `.claude/.last-test-run`, or that exist when the marker does not.
-    - **Classification.** Every stale path is classified.
-      - A path is "docs-only" when it lies under `docs/`, or is a `*.md` file outside any `src/` directory.
-      - A path is always "code" when it is a `*.scala`, `*.sbt`, or `*.java` file, lies under any `src/` directory, or lies under `modules/`, `tests/`, `project/`, `config/`, `prompts/`, or `docker/`. Every other path, including any unknown path, is also "code" (fail-closed).
-      - If every stale path is docs-only, the stop is allowed with no message. With the current source-file list, no detected path is docs-only, so this exemption changes no decision today.
-    - **`stop_hook_active`.** The hook reads this field from its stdin JSON the same way it reads its other fields. Only the JSON boolean `true` counts. A missing field, `false`, a string, unparseable input, or a missing `jq` all count as false.
-    - **First stop (the floor).** If code paths are stale (or the marker is missing) and `stop_hook_active` is false, the stop is blocked with exit 2 and the same message as before, telling the agent to run `sbt check`. The first stop after a code edit without a passing `sbt check` is always blocked. This stays a floor invariant.
-    - **Second stop (one block, then warn).** If code paths are stale and `stop_hook_active` is true, Claude Code is already continuing because of that first block. The stop is allowed with exit 0 and a visible warning: `{"systemMessage": "..."}` on stdout, and the same text on stderr. The warning says that tests were not verified after the last code edit, and that the step report, the reviewer, and the human gate must record this. An agent that stops this way reports it under TEST RESULTS and RISKS. `code-reviewer` and the human gate record it, and the work is not done until `sbt check` passes.
+    - **Detection.** It detects the files listed in section 9 that are newer than `.claude/.last-test-run`, or that exist when the marker does not. Phase 10 Session A repair 01 (ruling R4) widens detection from `prompts/schemas/**` to `prompts/**`, adds `docker/**`, and also detects `docs/**` and `*.md` files at any depth so that they can be classified. Root build dotfiles stay undetected (carried limitation: rarely edited, `build-engineer` only).
+    - **Classification.** Every stale path is classified (repair 01, ruling R4).
+      - A path is always "code" when it is a `*.scala`, `*.sbt`, or `*.java` file, lies under any `src/` directory, or lies under `prompts/`, `project/`, or `config/`. All of `prompts/**` is code, including `*.md` files, because `prompts/runtime/**` and `prompts/schemas/**` are loaded by code and tests. `project/**` and `config/**` were detected as code before amendment 7, so their `*.md` files stay code and no earlier block is lost.
+      - Otherwise a path is "docs-only" when it lies under `docs/`, or is a `*.md` file outside any `src/` directory and outside `prompts/`. Module README files such as `modules/x/README.md` are docs-only.
+      - Every other path, including `docker/**` and any unknown path, is "code" (fail-closed).
+      - If every stale path is docs-only, the stop is allowed with no message. A change set with at least one stale code path is never docs-only.
+    - **`stop_hook_active`.** The hook reads this field from its stdin JSON the same way it reads its other fields. Only the JSON boolean `true` counts. A missing field, `false`, a string, unparseable input, or a missing `jq` all count as false. The hook keeps no state between calls and decides from this field alone (repair 01, ruling R2).
+    - **First stop attempt (the floor).** If code paths are stale (or the marker is missing) and `stop_hook_active` is false, the stop is blocked with exit 2 and the same message as before, telling the agent to run `sbt check`. Claude Code sends `false` when the stop attempt does not follow a stop-hook block in the same turn, so the first stop attempt after a code edit with a stale or missing marker is always blocked. This stays a floor invariant.
+    - **Further stop attempts (one block, then warn).** If code paths are stale and `stop_hook_active` is true, the stop is allowed with exit 0 and a visible warning: `{"systemMessage": "..."}` on stdout, and the same text on stderr. Claude Code sends `true` on every further stop attempt in that turn while it is continuing because of a stop-hook block, so every such attempt is allowed with the warning, including attempts made after more code edits during that continuation. The warning says that tests were not verified after the last code edit, and that the step report, the reviewer, and the human gate must record this. An agent that stops this way reports it under TEST RESULTS and RISKS. `code-reviewer` and the human gate record it, and the work is not done until `sbt check` passes.
     - **Fresh marker.** The stop is allowed, as before.
     - **Marker and secrets.** The hook never writes or refreshes the marker, and never reads `.env` files or other secret material.
 
@@ -279,7 +280,7 @@
 | `format-scala.sh` | PostToolUse on Write, Edit, MultiEdit | formats a changed `.scala` file; no-op when no Scala file changed or no formatter is installed |
-| `verify-tests-ran.sh` | Stop and SubagentStop | blocks stopping when a tracked or untracked-but-not-ignored source file is newer than `.claude/.last-test-run`, or when source files exist and the marker does not. Source files: `*.scala`, `*.sbt`, `*.java`, `project/**`, `src/main/resources/**` and `src/test/resources/**` at any depth, `config/**`, and `prompts/schemas/**`; files under `target/` are ignored. No-op before `build.sbt` exists. A `SubagentStop` from `code-reviewer` is exempt, because it holds no write or shell tool. Amendment 7 (decision 24): stale paths are classified as docs-only or code, and unknown paths count as code. A stop with only docs-only changes is allowed silently. The first stop after a code edit without a fresh marker is blocked. If the stop input has `stop_hook_active` set to the JSON boolean `true`, the stop is allowed with a `systemMessage` warning, repeated on stderr, that tests were not verified; the report, the reviewer, and the human gate must record it. The hook never writes the marker. |
+| `verify-tests-ran.sh` | Stop and SubagentStop | blocks stopping when a tracked or untracked-but-not-ignored source file is newer than `.claude/.last-test-run`, or when source files exist and the marker does not. Source files: `*.scala`, `*.sbt`, `*.java`, `project/**`, `src/main/resources/**` and `src/test/resources/**` at any depth, `config/**`, `prompts/**`, and `docker/**`; `docs/**` and `*.md` files are also detected but only for classification; files under `target/` and root build dotfiles are not detected. No-op before `build.sbt` exists. A `SubagentStop` from `code-reviewer` is exempt, because it holds no write or shell tool. Amendment 7 (decision 24): stale paths are classified as docs-only or code (`prompts/**`, including `*.md`, is code; module README files are docs-only), and unknown paths count as code. A stop with only docs-only changes is allowed silently. The first stop attempt after a code edit with a stale or missing marker is blocked. Every further stop attempt whose input has `stop_hook_active` set to the JSON boolean `true`, including one made after more code edits, is allowed with a `systemMessage` warning, repeated on stderr, that tests were not verified; the report, the reviewer, and the human gate must record it. The hook never writes the marker. |
```
(For the `docs/agents.md` section 9 hunk, I removed the unchanged `guard-dangerous.sh` and `protect-constitution.sh` context rows from the display to keep it readable. The changed row is shown in full. The raw `diff -u` output with that context is in this run's command output.)

ASSUMPTIONS:
1. **R3 option chosen.** I did not take R3's other option of removing the dead branch. Instead I made the docs-only branch reachable by detecting `docs/**` and `*.md`. With that, (c) depends on the classification actually working. A docs path that is detected but not classified as docs-only is ignored before it can block, exactly as before.
2. **Stricter than the literal R4 wording.** R4's literal docs-only class would include `config/*.md` and `project/*.md`, which the ratified HEAD hook blocks today. Allowing them silently would weaken the test-stop floor invariant, so they stay code. `*.scala`, `*.sbt` and `*.java` files under `docs/` also stay code, as `docs/tools/Gen.scala` does at HEAD. The human and reviewer should confirm this. If the literal reading is wanted, it would need a ruling that explicitly accepts the narrowing.
3. **`modules/**` and `tests/**` no longer force code.** Per R4, module READMEs such as `modules/x/README.md` and `tests/README.md` are now docs-only. No such path was detected before this repair, so no earlier block is lost. A `docker/*.md` file is also docs-only under R4's wording, while every other `docker/**` file is code.
4. **Block message unchanged.** The blocked-stop message ("Why: ... Scala, Java, build, resource, configuration, or runtime-schema sources") is the same, following the "same message" requirement. It does not name prompts or container files.
5. **CLAUDE.md untouched.** It does not describe the stop hook's behaviour, and it is outside this repair's territory.

RISKS:
1. **Claude Code behaviour taken as given.** The R2 text relies on how Claude Code sets `stop_hook_active`: true for the rest of a turn after one stop-hook block. This is documented behaviour that I have not observed in this session. The decision rule itself is stateless and is covered by the tests.
2. **Edits are live now.** The hook edits were live in this session before ratification, since hooks are read on every call (same class as R7).
3. **Carried limitations:** root build dotfiles are not detected, file deletions are not detected, and the R5 `systemMessage` visibility limitation is unchanged.

MANUAL ACTION REQUIRED:
1. The human reviews the repair diff, in particular assumption 2.
2. The human ratifies amendment 7 in `docs/agent-runs/phase-10/human-gate.md` after code-reviewer step 2, then restarts Claude Code.
3. Optional: remove the scratch folders under `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/`. I did not delete them because the guard blocked the deletion.

BLOCKED-ON OWNER: none

BLOCKED-ON EVIDENCE: none. Two guard blocks occurred and I worked around neither by another route. The first was a scratch-directory deletion with a variable path; I deleted nothing and only created new empty folders. The second was the documented over-block on a grep of `.claude/settings.json`; I used the Read tool, which the guard rule permits.

NEXT GATE: repair scope step 2. code-reviewer reviews this repair diff only, in one read-only round: the R2 text matches the behaviour, (c) and (c2) can fail, the R4 tests are present and `prompts/**/*.md` counts as code, and nothing else changed. Then the human ratifies and restarts the session. No constitutional change takes effect before human ratification and a session restart.
