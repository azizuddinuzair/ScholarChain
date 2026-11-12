Step 1. Use the factory-engineer agent to repair .claude/commands/deploy.md per the code-reviewer findings from the Phase 1 probe run. Run in the foreground and wait for its result. Edit only factory-owned files.
- Rollback during deployment requires an explicit human approval at the time of rollback, consistent with decision 19; remove any wording that lets a pre-approved "rollback policy" substitute for that approval.
- Add a gate confirming the target account, Region, and environment before execution.
- Include scripts/plan.sh and the approved plan checksum in the prerequisites.
- Name the archive file as agent-report.md under docs/agent-runs/phase-NN/.
- State that deploy-engineer writes release records only under releases/**, as new files.
Rerun validate-agent-files.sh and report the diff.

Step 2. After Step 1 reports COMPLETE, use the code-reviewer agent for a final read-only review, in the foreground. Scope: the original findings in docs/agent-runs/phase-01/review-report.md, the repair-04 changes, the repair-05 changes, and .claude/agents/factory-engineer.md (manually amended by the human to list nested CLAUDE.md, CLAUDE.local.md, .claude/rules/**, and .claude/skills/**). Evidence to consider: validate-agent-files.sh passes; 127/127 hook cases and 13/13 extra cases passed; post-restart probes 1-7 and 9-15 passed, probe 8 not run (no Grep tool); factory-engineer edits to constitutional files succeeded with hooks active, confirming agent_type reaches hooks. Verify each finding against the files. Return APPROVE or REQUEST_CHANGES with severity, file and line, and owner. Do not edit any file.




## Result
Step 1: deploy.md repaired; validate-agent-files.sh PASS.
Step 2: code-reviewer returned REQUEST_CHANGES: F1 major (jq environment dump via braces), F2–F4 minor. Routed to repair-06.
Verbatim reports not archived; summary recorded by the human from the session output.