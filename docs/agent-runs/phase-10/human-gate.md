# Phase 10 human gate: Expose the runtime through RESTful microservices

Date: 2026-11-22. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT (human decision 2026-11-16, deadline-driven: one review round, plain tests).
Status: IN PROGRESS. Session A (constitutional amendment 7) is ratified below. Session B (the Phase 10 work order,
docs/agent-runs/phase-10/prompt.md) follows in a fresh session after a Claude Code restart.

## Session A: constitutional amendment 7
Owning agent: factory-engineer (.claude/hooks/**, docs/agents.md). Reviewer: code-reviewer (read-only; step 2
REQUEST_CHANGES with minors m1, m2 and question Q1; repair 01 review APPROVE with one minor).
Constitutional files changed: .claude/hooks/guard-dangerous.sh, .claude/hooks/verify-tests-ran.sh,
.claude/hooks/test-hooks.sh, docs/agents.md (amendment 7 and decision 24 in section 5). CLAUDE.md and
.claude/settings.json unchanged.

### A1. Starting state
Phase 9 accepted commit f9b18783c632d27c08987ce92f2bb0927976a481 (docs/agent-runs/phase-09/commit.txt); HEAD 6989bbc
"phase-09 human: accepted commit corrected to include runtime prompts"; clean tree, pushed (checked 2026-11-22 00:26).
Sources of the amendment: autograder V1 R03 (no DynamoDB or S3 Vectors delete patterns), autograder V1 O02 (overlapping
writer entries), Phase 9 incident I9 (verify-tests-ran.sh blocked a subagent and the orchestrator 9 times in a row,
twice), and the pending version-pin item from Phase 2.

### A2. What was reviewed
docs/agent-runs/phase-10/prompt-session-a.md, the factory-engineer step 1 report, the code-reviewer step 2 report,
docs/agent-runs/phase-10/repair-01.md, the factory-engineer repair report and the repair review (all in
agent-report.md and review-report.md, Session A sections).

### A3. Human rulings
- 2026-11-22 00:30: stop-hook option A: classify changed paths; docs-only changes never block; code changes block
  the first stop, and a further stop while stop_hook_active is true is allowed with a visible warning; unknown paths
  count as code. Written into prompt-session-a.md before launch.
- 2026-11-22 07:55: repair-01.md rulings R1 to R8 (accept one block then warn with an evidence rule; fix the decision
  24 wording; make test (c) able to fail and add (c2); widen detection to prompts/** and docker/**, prompts/**.md is
  code; Q1 accepted as a limitation; settings.json deny rules carried; hooks live before ratification and the
  orchestrator departures recorded).
- 2026-11-22 08:45: R4 interpretation: the stricter reading factory-engineer implemented is accepted. config/*.md,
  project/*.md, and .scala, .sbt or .java files under docs/ stay code (fail-closed; keeps every block the previous
  hook applied). Recorded here only; not pasted into a session.

### A4. Manual changes (disclosure)
- 2026-11-22 about 00:35: removed the two allow entries for scripts/emr-smoke-run.sh from .claude/settings.local.json
  (human-owned, gitignored), 41 to 39 rules, because that script can drive AWS and Phase 10 does not need it.
- After Session A ended: deleted its scratch folder under /tmp/claude-1000/ (left by a guard-blocked rm -rf).
- No human edits to agent-owned files.

### A5. Process incidents
- I1. Hook scripts are read on every call, so the edited guard and stop hook were live in Session A before
  ratification. "Effective only after ratification and restart" holds literally only for settings files. No harm.
- I2. Both subagents ran in the background in both rounds; the orchestrator reported that its Agent tool exposed no
  foreground switch. Steps still ran strictly one after another.
- I3. The first step 2 reviewer prompt replaced the step 1 diff with a placeholder note; the orchestrator stopped that
  reviewer before it reported and reran it with the full report. Only the rerun is archived.
- I4. Both rounds' subagent reports came back with <, > and & escaped as HTML entities; the orchestrator restored
  those characters in the archived reports and changed nothing else.
- I5. The guard held: it blocked two step 1 commands that contained blocked phrases only as text, and in the repair
  a scratch rm -rf with a variable path and a grep of settings.json mentioning a terraform phrase. No workaround;
  the Read tool was used instead.

### A6. Results
- Step 1: test-hooks.sh 387 passed; 18 of the new tests fail against the old hooks.
- Repair 01: test-hooks.sh 392 passed, 0 failed; three R4 tests fail against the pre-repair hook; deliberately
  broken copies show test (c) and test (c2) failing. bash -n and executable bits pass on every hook;
  .claude/settings.json parses; validate-agent-files.sh PASS; settings.json, format-scala.sh and
  protect-constitution.sh unchanged.
- Version pins: decision 22 (amendment 4) already pins Scala 3.3.x LTS, Spark 4.1.x and Hadoop 3.4.x to
  emr-spark-8.1.0; no change needed. The pending pin item is closed.

### A7. Decisions taken at the gate
- One block then warn accepted, with the evidence rule: every implementation step report pastes an observed passing
  sbt check tail after its last code edit, and code-reviewer checks it. Carried into the Session B work order.
- settings.json deny rules for the new forms: carried (guard-dangerous.sh is the enforcing control).
- Repair review minor m1: carried as a known limitation (loop limit reached).

### A8. Known limitations
- No test covers a *.md file under src/ outside the resources folders; removing *.md from the detection line would
  let such a file stop silently with all tests passing (repair review m1).
- The warning is a systemMessage shown to the human, not to the model; the orchestrator may not see a subagent's
  warning (Q1). Mitigated by the evidence rule.
- While stop_hook_active is true, every further stop is allowed with the warning, even after more edits (inherent to
  stop_hook_active).
- Root build dotfiles are not detected by the stop hook.
- The guard matches command text; the new forms are not mirrored as settings.json deny rules.

### Amendment 7 ratification
I, Uzair Azizuddin, reviewed the Session A work order, the factory-engineer step 1 and repair reports, the
code-reviewer step 2 and repair reviews, repair-01.md and the validation output recorded above. I ratify amendment 7
(guard-dangerous.sh DynamoDB and S3 Vectors delete patterns, the verify-tests-ran.sh loop fix with docs-only
classification, the nested-paths precedence rule, and decision 24) at the commit recorded on the next line, with the
rulings and limitations recorded in this section. It takes effect for Session B after a Claude Code restart.
Amendment 7 commit: 46bc5ed4bf8e1964a3f4ed271fa698adde15c814
