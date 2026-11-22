# Phase 10 Session A repair 01 (amendment 7)

Date: 2026-11-22, about 07:55 CST. Human architect: Uzair Azizuddin.
Source: docs/agent-runs/phase-10/review-report.md, Session A (REQUEST_CHANGES: minors m1, m2; question Q1), and the
orchestrator's list of decisions for the human.

## Human rulings
R1. One block, then warn: accepted (confirms the ruling of 2026-11-22 00:30). Evidence rule: every implementation
    step report must paste an observed passing `sbt check` tail run after its last code edit; code-reviewer checks
    it; a stop that passed with the warning and has no later passing sbt check is a reportable finding.
R2. m1: correct the text in docs/agents.md decision 24 and the verify-tests-ran.sh header to the actual behaviour:
    the first stop attempt after a code edit with a stale or missing marker is blocked; any further stop attempt
    while stop_hook_active is true, including after more edits, is allowed with the warning. No behaviour change.
R3. m2: test (c) must fail if docs-only handling breaks. If docs paths are filtered out before classification so the
    docs-only branch is unreachable, remove the dead branch and state in the hook header that docs paths are
    excluded from change detection. Either way add test (c2): a mixed change (one docs file plus one code file) with
    a stale marker and stop_hook_active false is blocked. Show (c) and (c2) failing against a deliberately broken
    copy of the hook in a temporary directory (not committed), or explain exactly why each would fail.
R4. Widen detection: the hook must detect changes under prompts/** and docker/**. prompts/** always counts as code,
    including .md files (prompts/runtime and prompts/schemas are loaded by code and tests). The docs-only class is
    therefore: files under docs/**, and *.md files outside any src/ directory and outside prompts/**. Module README
    files stay docs-only. Add tests: prompts/runtime/x.md change, stale marker -> blocked; docker/x change, stale
    marker -> blocked; modules/x/README.md change alone, stale marker -> allowed with no warning. Root build
    dotfiles stay undetected (carried limitation: rarely edited, build-engineer only).
R5. Q1 (systemMessage is shown to the human, not the model; the orchestrator may not see a subagent's warning):
    accepted as a known limitation; no hook change. R1's evidence rule is the mitigation.
R6. settings.json deny rules for the new forms: not in this amendment; guard-dangerous.sh is the enforcing control.
    Carried.
R7. Edited hook scripts were live in this session before ratification (hook scripts are read on every call): recorded
    in the gate as an incident; no action.
R8. Orchestrator departures (subagents ran in the background, first reviewer run stopped and rerun with the full
    report, HTML entities restored in the archived reports): accepted and recorded in the gate.

## Repair scope
1. factory-engineer fixes R2, R3 and R4 only, in .claude/hooks/** and docs/agents.md. Rerun test-hooks.sh, bash -n on
   every hook, the executable-bit check, the settings.json parse and validate-agent-files.sh; paste observed output,
   the complete repair diff and full repository-relative paths.
2. code-reviewer reviews the repair diff only (one round, read-only): R2 text matches behaviour; (c) and (c2) can
   fail; R4 tests present and prompts/**.md is code; no other change.
3. Delegate both in the foreground (run_in_background false). Paste this file and the original work order into each
   subagent prompt, and the complete factory-engineer repair report into the reviewer prompt.
4. The orchestrator appends both reports to docs/agent-runs/phase-10/agent-report.md and review-report.md under
   "## Session A repair 01" using the Edit tool, without changing existing content, then stops.
Loop limit: this is the only repair round. Remaining minors become known limitations in the gate.
