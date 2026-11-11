Repair .claude/agents/factory-engineer.md. Edit only that file.

1. Add docs/agent-runs/README.md to the owned artifacts. Keep the prohibition on modifying any other file under docs/agent-runs/, which holds human-owned phase records.

2. Replace the open-ended reviewer definition with an explicit rule: code-reviewer is a reviewer-class agent and receives no Write, Edit, NotebookEdit, or other write-capable tool. test-engineer is not reviewer-class; it may receive Write and Edit limited to test territories and must never edit production code. Any future agent whose role is review or audit only is reviewer-class.

3. Remove the statement allowing narrowing of tools, ownership, or autonomy without ratification. All constitutional changes, including narrowing, require human ratification.

4. In the Validation section, replace "You may not rely on git" with: read-only git commands (git status, git diff, git log, git show) are permitted for producing the diff report; all history-changing git commands remain forbidden.

Do not change anything else. Print the complete updated file and a list of exactly what changed, then stop.