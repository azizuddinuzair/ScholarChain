Step 1. Use the factory-engineer agent to repair the final review findings. Run in the foreground and wait for its result. Edit only factory-owned files.

F1. Environment dumps via jq:
- Move Bash(jq:*) from the allow list to the ask list in .claude/settings.json.
- In guard-dangerous.sh, when a command invokes jq, check the entire normalized command (not only the first segment) for env or $ENV as a jq expression, including inside braces, parentheses, and string interpolation. Block all such forms.
- Add hook test cases: jq -n '{a:env}', jq -n '{x:$ENV.HOME}', jq -n '(env)', jq -n '"\(env)"', jq -n env, jq -n '[env]', jq -n 'env|keys' — all exit 2. Keep jq '.name' file.json and jq empty file.json at exit 0.
- Confirm the "environment dumps are blocked" wording in CLAUDE.md and docs/agents.md now matches the mechanism.

F2. Update decision 17 in docs/agents.md: the human has amended factory-engineer.md to list nested CLAUDE.md, CLAUDE.local.md, .claude/rules/**, and .claude/skills/**; the gap is closed.

F3. The human explicitly authorizes exactly these edits to .claude/agents/factory-engineer.md, and nothing else: (a) update the description line to also list docs/agent-runs/README.md, CLAUDE.md and CLAUDE.local.md at any depth, .claude/rules/**, and .claude/skills/**; (b) change the owned-artifact globs from /* to /** to match docs/agents.md. Do not change tools, laws, or any other text.

F4. In .claude/commands/deploy.md, reorder so that no prerequisite refers to a gate defined later; place the human approval gates before any step that depends on them.

Rerun validate-agent-files.sh and the full hook test suite with the new F1 cases. Report the diff and exit codes.

Step 2. After Step 1 reports COMPLETE, use the code-reviewer agent, in the foreground, for a read-only review limited to the repair-06 changes and findings F1-F4. Verify each fix against the files, including by reading the new hook test cases. Return APPROVE or REQUEST_CHANGES. Do not edit any file.




## Result
COMPLETE. factory-engineer and code-reviewer reports in agent-report.md and review-report.md. Validator PASS; test-hooks.sh 195 passed, 0 failed. Code review: APPROVE.