Step 1. Use the factory-engineer agent to apply these human ratification decisions to the factory-owned files. Edit only factory-owned files. Do not touch docs/course-spec.md, LICENSE, or docs/agent-runs/phase-*.

1. Dependency ownership (value/structure split): project/Versions.scala contains version values only; dependency-updater is its sole writer after Phase 2, including adding new version entries. build-engineer owns project/Dependencies.scala (library coordinates), build.sbt, and all other project/* files. To add a dependency, build-engineer adds coordinates and returns BLOCKED-ON dependency-updater for the version entry. To remove one, build-engineer removes the coordinates and dependency-updater removes the unused version entry.
2. docker/** is owned by build-engineer.
3. config/** is owned by domain-engineer (this includes config/local-placeholders.conf).
4. evaluation/** is owned by experiment-engineer, except evaluation/entity-resolution/** (entity-resolution-engineer) and evaluation/entity-resolution/gold-labels.csv (human-owned).
5. Remaining unassigned prompts/** paths stay open; agents return BLOCKED-ON.
6. The build-engineer empty-directory rule is accepted as documented.
7. Carried risk for later phases: the hadoop -> entityResolution dependency must not put LLM or AWS SDK clients on the Hadoop classpath. Record this in docs/agents.md as an open risk owned by build-engineer (Phase 2) and entity-resolution-engineer (Phase 5).

Rerun validate-agent-files.sh, the guard test cases, and the collision, orphan, and one-writer audits. Report the diff and results.

Step 2. After Step 1 reports COMPLETE, use the code-reviewer agent to perform a read-only adversarial review of the complete Phase 1 control plane: CLAUDE.md, docs/agents.md, docs/agent-runs/README.md, .claude/settings.json, every file in .claude/agents/, .claude/hooks/, .claude/commands/, and .mcp.json. All are new untracked files, so review their full contents. Review for: ownership gaps or overlaps, reviewer agents with write tools, hook bypasses, permission rules that fail to block what the spec requires, secrets exposure, rules that contradict each other, and claims in the documents that the hooks do not actually enforce. Verify each finding against the actual file. For each finding give severity, file and line, a concrete example, and the owning agent. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

Stop after the review and present both reports.



## Result
Step 1: factory-engineer applied all 7 decisions. validate-agent-files.sh: RESULT: PASS. 75 hook test cases passed. Audits passed.
Step 2: the code-reviewer run was interrupted twice (session and window closed). It was rerun in a fresh session with the work order recorded at the top of review-report.md. Verdict: REQUEST_CHANGES (1 critical, 7 major, 7 minor). Routed to repair-04.
Verbatim factory-engineer report not archived; summary recorded by the human from the session output.