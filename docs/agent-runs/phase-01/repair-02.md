A previous attempt at this work order was interrupted before completion, so the factory-owned files may be partially updated. Before editing, inspect the current state of CLAUDE.md, docs/agents.md, and .claude/agents/deploy-engineer.md and report which of the 12 decisions below are already applied, partially applied, or missing. Then apply only what is missing, so that every decision is fully and consistently applied. Do not duplicate content that is already present.

[Use the factory-engineer agent to apply the following human ratification decisions to the Phase 1 constitutional files. Edit only factory-owned files. Do not touch docs/course-spec.md, LICENSE, or docs/agent-runs/phase-*.

Accepted as proposed: module folder names (modules/entity-resolution, modules/spark); code-reviewer with no Bash; name-based constitutional protection documented as a RISK; MCP servers remain unverified and no agent receives MCP tools; guard over-blocking; infra-engineer owns all of .github/**; only sbt markTestRun writes .claude/.last-test-run; live AWS inspection by infra-engineer requires per-command human approval; permission rules assume Claude Code starts from the repo root.

Decisions to apply:
1. Version ledger: dependency versions live in project/Versions.scala. build-engineer creates it in Phase 2; after Phase 2 ratification, dependency-updater is its sole writer. build-engineer owns build.sbt and all other project/* files.
2. Blocking keys: entity-resolution-engineer owns pure blocking-key and match-feature functions in modules/entity-resolution. hadoop-engineer owns MapReduce jobs that call them. Module dependencies: hadoop depends on core and entityResolution; entityResolution depends on core only. Update CLAUDE.md boundaries and confirm no cycle.
3. Prompts: entity-resolution-engineer owns prompts/entity-resolution/**. rag-engineer owns prompts/runtime/** and prompts/schemas/**.
4. Gold set: entity-resolution-engineer owns evaluation/entity-resolution/** except evaluation/entity-resolution/gold-labels.csv, which is human-owned. Labels must never be read by matching logic under src/main.
5. Releases: grant deploy-engineer Write, restricted in its role file to releases/** only. It still never edits Terraform, scripts, or application source.
6. Evidence: evidence/** is owned by deploy-engineer and written only by running scripts/archive-evidence.sh. Bulk evidence goes to S3 with manifests committed.
7. Dependency update reports: no separate files; reported in dependency-updater's final report only.
8. Tests sbt project: build-engineer defines an sbt subproject rooted at tests/; test-engineer owns all files under tests/**.
9. .claude/settings.local.json is human-owned and must be gitignored (build-engineer adds the rule in Phase 2). Agents never write it.
10. Local secret placeholders: config/local-placeholders.conf, owned by domain-engineer, containing placeholder names only. Real secret values exist only in the human's shell environment.
11. Any new top-level path not in the ownership map: agents return BLOCKED-ON to the human; assigning an owner is a constitutional change.
12. Phase records: the orchestrator may write agent-report.md, review-report.md, and test-report.md under docs/agent-runs/phase-NN/. It must never write prompt.md, human-gate.md, commit.txt, or repair-NN.md, which are human-owned.

Remove these items from the unresolved-paths section of docs/agents.md and record them as ratified decisions. Then rerun validate-agent-files.sh, the guard self-tests, and the collision, orphan, and one-writer audits. Report the diff, validation output, and any remaining open items. Stop.]



## Result
factory-engineer inspected the files and found none of the 12 decisions applied, then applied all 12. validate-agent-files.sh: RESULT: PASS. 62 hook test cases passed. Collision, orphan, and one-writer audits passed. Open items (dependency handling after Phase 2, docker/**, unassigned prompts/evaluation/config paths, empty-directory rule) routed to repair-03. Verbatim report not archived; summary recorded by the human from the session output.