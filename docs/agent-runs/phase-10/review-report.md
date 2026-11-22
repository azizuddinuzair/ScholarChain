# Session A: amendment 7

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 Session A, Step 2 (one round, read-only): review of the constitutional amendment 7 diff that factory-engineer prepared in Step 1.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used only Read and Grep on these files:
- `/home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh`
- `/home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh`
- `/home/rezas/ScholarChain/.claude/hooks/test-hooks.sh`
- `/home/rezas/ScholarChain/docs/agents.md`
- `/home/rezas/ScholarChain/.claude/settings.json`
- `/tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/old-hooks/guard-dangerous.sh` (the pre-change copy)

TEST RESULTS: I could not run any test, so all the evidence here is factory-engineer's observed output:
- `bash .claude/hooks/test-hooks.sh`: 387 passed, 0 failed, exit 0.
- The same suite against the pre-change hooks: 369 passed, 18 failed, exit 1. So the new cases fail on the old behaviour.
- `bash -n` and the executable-bit check passed on all six hooks.
- `settings.json` and `.mcp.json` parse as JSON.
- `validate-agent-files.sh`: RESULT: PASS.

This evidence supports the guard change. It supports the stop-hook change, except that the docs-only branch is never run by any test (finding m2). `sbt check` was not needed, because no Scala or build source changed.

VALIDATION RESULTS:

Verdict: **REQUEST_CHANGES** (two minor findings, both owned by factory-engineer; no critical or major finding).

**Check 1: guard patterns.** Confirmed by reading the code.
- `guard-dangerous.sh:203-232` adds the DynamoDB and S3 Vectors rules. They match on `$norm`, the whole command with quotes, backslashes and newlines turned into spaces. So they catch the command inside `bash -c` and `sh -c`, after `env` and `VAR=value` prefixes, across line continuations, newlines and `&&` / `;` / `||` chains. `${S}` allows global options such as `--region`.
- Test cases cover each new pattern, including the `bash -c` and `env` forms (`test-hooks.sh:141-179`). Read-only allow cases are at `:181-193`.
- No listed read-only command hits any rule. Each new rule is tied to its operation name, and the generic rule at `:233` matches none of `describe-*`, `list-*`, `get-*`, `query`, `scan` or `query-vectors`.
- No existing rule was weakened. The old copy's Terraform (`:90`, `:95`), `s3 rb` (`:154`), EMR (`:177`), generic destructive-AWS (`:187`) and secret-material (`:337`) lines are identical to the new `:94`, `:99`, `:158`, `:181`, `:233` and `:383`.
- The course-required coverage already had tests: `test-hooks.sh:74`, `84`, `123`, `125`, `130`, `133`, `282`, and `198-202`.

**Check 2: stop hook.**
- The first stop is blocked when `stop_hook_active` is not the JSON boolean `true` (`verify-tests-ran.sh:62-65`, `:123-135`). The block message is unchanged.
- Bad input fails closed: when stdin is unparseable or empty, `jqr` returns empty, so the hook treats it as false and blocks.
- I traced the three probe paths you asked about:
  - `modules/x/src/main/scala/A.scala` is detected and classified as code, so it blocks.
  - `config/*.conf` is detected, and `is_docs_only` returns 1 at `:83`, so it blocks.
  - `modules/x/README.md` and `prompts/runtime/*.md` are never detected (`:93-99`). This gap existed before the change; the docs-only rule plays no part. It is disclosed in RISKS 3 of the Step 1 report.
- The docs-only rule cannot exempt any path that is detected today. `is_docs_only` returns false for any `*.scala`, `*.sbt` or `*.java` file, anything under a `src/` directory, and anything under `modules/`, `tests/`, `project/`, `config/`, `prompts/` or `docker/`.
- Only one Stop hook and one SubagentStop hook are wired (`settings.json:216-226`), so `stop_hook_active` can only be true because this hook blocked once.

**Check 3: messages and ownership.**
- Every new block message gives what was blocked, why, and who may do it and how.
- The O02 paragraph (`agents.md:50`) only restates the existing most-specific-row rule. No owner changes.
- Decision 24 (`agents.md:171-181`) changes no owner.
- The D06 claim matches decision 22's text: Scala 3.3.x LTS, Spark 4.1.x and Hadoop 3.4.x against `emr-spark-8.1.0`.

**Check 4: territory.** Git status shows only the three hook files and `docs/agents.md` modified, plus the untracked, human-owned `docs/agent-runs/phase-10/`. `CLAUDE.md` and `settings.json` are untouched. There is no ownership violation.

Findings, grouped by owner. Both are owned by factory-engineer.

- **m1 (minor): decision 24 overstates the test-stop guarantee.** Locations: `/home/rezas/ScholarChain/docs/agents.md:178` and `/home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh:24-25`.
  - The text says "The first stop after a code edit without a passing `sbt check` is always blocked."
  - Failing sequence:
    1. Edit `A.scala` and stop. The hook blocks (`stop_hook_active` false).
    2. During the continuation, edit `B.scala` and stop again. Claude Code sends `stop_hook_active: true`, and `:111-121` allows the stop with a warning.
  - So the first stop after the `B.scala` edit is not blocked. The hook cannot tell edits made before the block from edits made after it. Test case (b) (`test-hooks.sh:555`) reuses the fixture without regard to edit timing, so it would not catch this either.
  - Impact: the constitution, which the human is asked to ratify, states a floor invariant more strongly than the hook enforces it. A second Stop hook added later would also make `stop_hook_active` true without this hook ever blocking.
  - Fix: reword both places to say "the first stop in each stop-hook continuation (`stop_hook_active` false) is blocked; any later stop in that continuation, including after further code edits, is allowed with the warning". Optionally also note the dependence on this being the only Stop/SubagentStop hook.

- **m2 (minor): test case (c) passes even when the docs-only logic is broken.** Location: `/home/rezas/ScholarChain/.claude/hooks/test-hooks.sh:561-562` (case (c)), against `/home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh:78-88,93-99`.
  - The paths in case (c) (`docs/notes.md`, `README.md`, `modules/x/README.md`) are filtered out by the detection list at `:93-99` before `is_docs_only` runs.
  - Failing change: replace the body of `is_docs_only` with `return 1`, or delete the `docs_stale` branch. All 387 tests would still pass.
  - Impact: the docs-only branch is dead code that no test runs, and the label "(c) docs-only change, stale marker -> allowed" suggests coverage that does not exist. The risk is low, because a broken branch fails closed.
  - Fix: relabel (c) to say docs paths are not detected. Then either state in decision 24 that the branch is unreachable today (already partly said at `agents.md:176`), or add a unit-style case that would fail if the branch were removed.

Questions (not verified, so not findings):
- Q1. Claude Code shows a `systemMessage` to the user, not to the model. For a SubagentStop, I could not confirm from the repository whether the orchestrator ever sees the warning. The first block message is byte-identical to the old one and says nothing about the reporting duty. In practice, recording the duty depends on the agent following decision 24 and on the human watching the UI.

ASSUMPTIONS:
- `git diff` against HEAD matches the diff pasted in the Step 1 report. I checked key lines against the scratchpad copy of the old hook and against the working tree, but I could not run git.
- Claude Code sets `stop_hook_active` true only while it is continuing because a Stop/SubagentStop hook blocked, as its documentation describes.

RISKS:
- As the Step 1 report says (its RISKS 1), the hooks are already live in this session before ratification.
- One block, then warn, lets an agent finish without tests on its second stop. This was ruled by the human, and the human should ratify it knowingly (see m1).
- Heuristic gaps that remain (accepted under section 6):
  - A request body passed through a variable or command substitution gets through, for example `aws dynamodb transact-write-items --transact-items "$(cat t.json)"`: there is no `file://` and no literal `delete`.
  - `aws dynamodb update-time-to-live`, which deletes items through TTL, is not covered. It was not in scope.
- The `settings.json` deny rules do not cover the new DynamoDB update and transact forms (Step 1 RISKS 7).

MANUAL ACTION REQUIRED: The human writes `repair-01.md` for m1, and optionally m2, and decides on one block, then warn, knowingly.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The human writes `repair-01.md`. factory-engineer repairs m1 and m2 and reruns `test-hooks.sh` and `validate-agent-files.sh` with observed output. Then the human ratifies in `docs/agent-runs/phase-10/human-gate.md`, restarts the session, and runs the post-restart probes.

## Session A repair 01

**Verdict: APPROVE.** I found one minor test gap and one question for you. I checked everything by reading the files, not by running anything.

**What I checked**

- **R2 (the text matches the behaviour).** The hook keeps no state between calls and decides only from `stop_hook_active` (`verify-tests-ran.sh:73-76`, `:123-148`). The new header text (`:29-42`), decision 24 (`docs/agents.md:178-180`) and the section 9 row (`docs/agents.md:283`) all describe the actual behaviour:
  - The first stop attempt after a code edit, with a stale or missing marker, is blocked with exit 2.
  - Every further attempt with `stop_hook_active` true is allowed with the warning, including attempts made after more edits.
  - The behaviour itself is unchanged: the decision logic is the same as in the scratch `before/` copy (`before/verify-tests-ran.sh:110-139`).
- **R3 (tests (c) and (c2) can fail).** The new detection line `docs/*|*.md) ;;` (`verify-tests-ran.sh:110`) means docs paths now reach the docs-only branch, so that branch can run.
  - (c) (`test-hooks.sh:564-565`) is a "silent" case. If a docs path were wrongly treated as code, the hook would exit 2 and (c) would fail. That matches the reported b1 result.
  - (c2) (`test-hooks.sh:566-567`) expects a block. If docs files exempted a mixed change, the hook would exit 0 and (c2) would fail. That matches the reported b2 result.
- **R4 (new detection and classification).** Detection now includes `prompts/*` and `docker/*` (`:109`). In `is_docs_only`, the code rules for `prompts/*`, `project/*` and `config/*` come before the docs rules (`:95`), so `prompts/**/*.md` counts as code. All the required tests are present (`test-hooks.sh:569-576`): `prompts/runtime/x.md` blocked, `docker/x` blocked, `modules/x/README.md` allowed with no warning.
- **No weakening.** Every path the hook detected before (`*.scala`, `*.sbt`, `*.java`, `project/*`, `src/*/resources`, `config/*`, `prompts/schemas/*`) is still code. Taking `modules/*` and `tests/*` out of the code rule loses no block, because no `*.md` file outside `src/` under those folders was detected before. The change only adds new blocks: all of `prompts/**`, all of `docker/**` except `*.md` files, and `*.md` files under `src/` outside the resources folders.
- **Scope.** Only `verify-tests-ran.sh`, `test-hooks.sh` and `docs/agents.md` changed, and each matches the reported diff.

**Question for you (not a defect):** the factory-engineer applied R4 more strictly than its literal wording. `config/*.md`, `project/*.md` and `*.scala`/`*.sbt`/`*.java` files under `docs/` stay code. Read literally, R4 would make them docs-only. But the ratified hook at HEAD blocks them today, so the literal reading would weaken the test-stop floor. The stricter version is safe; please confirm it in the gate.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 Session A repair 01, repair scope step 2: review of the factory-engineer repair diff only (R2, R3, R4), one round, read-only.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only). Read: /home/rezas/ScholarChain/.claude/hooks/verify-tests-ran.sh, /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh (lines 500-613), /tmp/claude-1000/-home-rezas-ScholarChain/b142d0fe-fbc4-4b5d-b851-aeb3bd4d2ae2/scratchpad/before/verify-tests-ran.sh; Grep of /home/rezas/ScholarChain/docs/agents.md for the decision 24 and section 9 text.
TEST RESULTS: Evidence given: the factory-engineer's observed output of `bash .claude/hooks/test-hooks.sh` (RESULT: 392 passed, 0 failed), plus runs against the broken scratch copies b1 (c fails), b2 (c2 fails), b3 (23 failures) and the pre-repair hook (the 3 R4 block tests fail). The test logic I read is consistent with each of those results. No sbt check is needed: the change touches no application source, and none of the changed files is a source file that the stop hook detects. The evidence supports the change.
VALIDATION RESULTS: APPROVE.
  R2: PASS. verify-tests-ran.sh:29-42, docs/agents.md:178-180 and docs/agents.md:283 match the stateless logic at verify-tests-ran.sh:73-76 and :123-148, which is unchanged from before/verify-tests-ran.sh:110-139.
  R3: PASS. The docs-only branch can now run (verify-tests-ran.sh:110). (c) at test-hooks.sh:564-565 fails if a docs path is classified as code (exit 2 against an expected silent exit 0). (c2) at test-hooks.sh:566-567 fails if docs files exempt a mixed change set (exit 0 against an expected block).
  R4: PASS. verify-tests-ran.sh:109 detects prompts/* and docker/*. verify-tests-ran.sh:95 makes all of prompts/** code before the *.md rule. Tests are at test-hooks.sh:569-576.
  No weakening: every path detected before the repair is still classified as code. Scope: only the three named files changed, matching the diff.
  Findings by owning agent:
  factory-engineer:
  - m1 (minor). Location: verify-tests-ran.sh:110 (the `*.md` detection) together with test-hooks.sh:595. The only path class that depends on the new `*.md` detection to be blocked is a *.md file under src/ outside the resources folders, and no test covers it. Test l uses src/main/resources/notes.md, which the resources pattern at :108 already detects. Failing input: delete `|*.md` from line 110. All 392 tests still pass, yet a stale `modules/x/src/main/scala/notes.md` (marker older, stop_hook_active false) goes from blocked (exit 2) to allowed silently (exit 0). Impact: a future edit could narrow detection without any test failing. This is low risk, because these files are rarely edited and are not compiled. Per the loop limit, this becomes a known limitation in the gate. No repair is required in this round.
  Questions (not findings):
  - Q1. Report assumption 2: config/*.md, project/*.md and *.scala/*.sbt/*.java under docs/ stay code. That is stricter than R4's literal docs-only class (verify-tests-ran.sh:93,95; docs/agents.md:174-175). It avoids weakening blocks that the HEAD hook enforces today. The human should confirm it in human-gate.md.
ASSUMPTIONS: The guard-dangerous.sh changes shown in git status come from the original Session A step 1 and are outside this repair diff, as the report says. The scratch before/ copy holds only the three repaired files, so I could not check guard-dangerous.sh against a pre-repair copy. The b1, b2, b3 and old run outputs are taken from the report; I could not rerun them.
RISKS: R2's wording depends on Claude Code keeping stop_hook_active true for the rest of a turn after one stop-hook block. That is documented behaviour, not observed in this session (the report's RISK 1). The R5 systemMessage visibility limitation, root build dotfiles not being detected, and deletions not being detected are carried. The edited hooks were live before ratification (R7).
MANUAL ACTION REQUIRED: The human confirms Q1 (the stricter R4 classification) and records m1 as a known limitation in /home/rezas/ScholarChain/docs/agent-runs/phase-10/human-gate.md, then ratifies amendment 7 and restarts Claude Code.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends this report to /home/rezas/ScholarChain/docs/agent-runs/phase-10/review-report.md under "## Session A repair 01", then the human ratifies in human-gate.md and restarts the session.
```
