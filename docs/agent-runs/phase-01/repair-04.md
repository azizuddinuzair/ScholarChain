Use the factory-engineer agent to repair the Phase 1 control plane per the code-reviewer findings in docs/agent-runs/phase-01/review-report.md and the human decisions below. Edit only factory-owned files. Run it in the foreground and wait for its result.

FIX:
C1. In guard-dangerous.sh and protect-constitution.sh, block any git command containing --output or --output= (any form), and treat it as a file-writing command. Keep read-only git status/diff/log/show otherwise allowed.
M2. Block Write, Edit, and shell writes (touch, redirection, cp, mv, tee, etc.) targeting .claude/.last-test-run. Document that only the sbt markTestRun task creates it.
M3. Add Read deny rules and guard patterns for: ~/.terraform.d/credentials.tfrc.json, ~/.config/gh/**, ~/.docker/config.json, ~/.kube/**, **/*.p12, **/*.pfx, **/*.jks, **/*.keystore.
M4. Block environment dumps in guard-dangerous.sh: bare env or printenv, jq using env or $ENV, set with no arguments, export -p, declare -x, and cat or reading /proc/*/environ.
M5. Classify as constitutional (factory-engineer only): any CLAUDE.md at any depth, CLAUDE.local.md at any depth, .claude/rules/**, .claude/skills/**. Add deny rules for Edit(~/.claude/**). Update the ownership map.
m1. Rollback: deploy-engineer is the only agent that executes scripts/rollback.sh, after human approval. incident-responder diagnoses, recommends rollback, and writes docs/incidents/**, but never executes rollback. Make rollback.md, incident.md, and both role files consistent.
m2. Version ownership: project/Versions.scala holds library dependency versions only (dependency-updater). sbt version (project/build.properties), plugin versions (inline in project/plugins.sbt), and the scalafmt version (.scalafmt.conf) are owned by build-engineer; dependency-updater proposes updates to them via BLOCKED-ON build-engineer.
m4. verify-tests-ran.sh treats as source changes: *.scala, *.sbt, *.java, project/**, src/main/resources/**, src/test/resources/**, config/**, prompts/schemas/**.
m5. guard-dangerous.sh also blocks: aws s3 rm (with or without --recursive), git checkout -- . and git checkout -- <dir>, git restore . , git rebase, git commit --amend, git stash (all forms that drop or include untracked files).
m7. build-engineer owns .dockerignore, .jvmopts, .sbtopts, .gitattributes, .editorconfig.

DOCUMENT AS ACCEPTED RISKS (correct any wording in CLAUDE.md, docs/agents.md, docs/agent-runs/README.md, or role files that claims stronger enforcement than the mechanism provides):
M1. Shell-command path checks are heuristic and can be bypassed by indirection (cd, globs, variables, symlinks, unlisted tools). Permission prompts and human review are the second layer.
M6. A deleted, emptied, or crashing hook fails open; validate-agent-files.sh and the post-restart probes are the detection mechanism.
M7. sbt executes build and test code; build files are reviewed by code-reviewer before ratification.
m3. releases/** new-files-only, deploy-engineer shell writes, and append-only phase records are enforced by convention and review, not by hooks.
m6. MCP server images and packages will be pinned to exact versions when a server is first enabled; all servers are currently disabled.

Then: rerun validate-agent-files.sh and show its full output. Rerun the guard and protect-constitution test cases and add cases covering every FIX item above (pipe sample JSON; never execute the dangerous command). Show exit codes. Report the diff, all results, and any item you could not implement with the reason. Stop.




## Result
COMPLETE. Full factory-engineer report in agent-report.md. Validator PASS; 127/127 hook cases and 13/13 extra cases passed. Followed by restart and post-ratification probes (see human-gate.md).