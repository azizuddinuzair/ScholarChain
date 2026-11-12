Phase 1 control-plane review by code-reviewer (read-only). Verdict: REQUEST_CHANGES.

I found 1 critical, 7 major and 7 minor findings, plus 4 open questions. I checked every finding against the file text quoted below. I could not run anything, so a runtime probe has to confirm each bypass. Almost every finding belongs to `factory-engineer`.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 1 read-only adversarial review of the full control plane (`docs/agent-runs/phase-01/repair-03.md`, Step 2). Files reviewed in full: CLAUDE.md, docs/agents.md, docs/agent-runs/README.md, .claude/settings.json, all 18 files in .claude/agents/, all 5 hooks, all 5 commands, .mcp.json. I also checked docs/course-spec.md lines 324-392 and 925-979.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)

TEST RESULTS: The work order included no test evidence: no `validate-agent-files.sh` output, no guard probe output, and no `factory-engineer` report. Nothing I was given shows the validator or the hooks passing. Under reviewer law 4 this alone rules out APPROVE.

VALIDATION RESULTS:

VERDICT: REQUEST_CHANGES

Findings, grouped by owning agent.

=== factory-engineer ===

C1 (critical): an always-allowed `git diff --output=` command can overwrite constitutional files and switch off the guard.
- Where:
  - `/home/rezas/ScholarChain/.claude/settings.json` lines 11-13 always allow `"Bash(git diff:*)"`, `"Bash(git log:*)"` and `"Bash(git show:*)"`.
  - `/home/rezas/ScholarChain/.claude/hooks/protect-constitution.sh` line 134: the `writer` list has no `git diff`, `git log` or `git show`. Line 147 only treats `>` and `>>` as redirection.
- Failure input:
  - `git diff --output=.claude/hooks/guard-dangerous.sh` with no changes writes an empty diff to that file. The guard becomes an empty script that exits 0, so it is off.
  - `git diff --no-index --output=CLAUDE.md /dev/null /tmp/x` writes attacker text (as `+` lines) into auto-loaded project memory.
- Why it gets through: no permission prompt (allow list). guard-dangerous has no matching pattern. protect-constitution sees a protected name but no "writer" word, so it allows the call.
- Impact: any agent with Bash (15 of 18) can switch off the safety floor or rewrite the constitution with no human in the loop. This breaks course-spec line 387 ("Block direct modification of ... constitutional files by non-factory agents").

M1 (major): the shell checks in protect-constitution are easy to bypass, but the documents describe them as enforcement.
- Where: `protect-constitution.sh` lines 130-134 and 143-161.
  - Line 130 `prot_c` matches `\.claude/(agents|hooks|commands)/`, so it needs a trailing slash.
  - Line 131 `prot_h` and line 132 `prot_r` need the full repo-relative path.
  - Line 133 `prot_e` needs `evidence/` with a slash.
- Bypasses, each checked against the regexes:
  - (a) Directory target without a slash: `cp /tmp/code-reviewer.md .claude/agents`, `rm -fr .claude/hooks`, `chmod -R -x .claude/hooks`, `cp m.json evidence`, `cp /tmp/gold-labels.csv evaluation/entity-resolution/`.
  - (b) Change directory first: `cd .claude/hooks && sed -i 's/exit 2/exit 0/' guard-dangerous.sh`, `cd docs/agent-runs/phase-01 && printf x > human-gate.md`, `cd evaluation/entity-resolution && sed -i 1d gold-labels.csv`, `cd .claude && cp /tmp/x settings.local.json`, `cd docs && sed -i x agents.md`.
  - (c) Split flags: `perl -p -i -e ... CLAUDE.md`. The regex `perl[[:space:]]+-[a-zA-Z]*i` accepts only one flag group.
  - (d) Globs or variables: `sed -i x .claude/hook?/guard-dangerous.sh`, or `f=CLAUDE.md; : > "$f"` (the target `"$f` is not checked).
  - (e) Symlink first: `ln -s .claude/hooks h; sed -i x h/guard-dangerous.sh`.
  - (f) Commands missing from the writer list: rsync, patch, `awk -i inplace`, tar/unzip, and `git stash -u`. Every Phase 1 file is currently untracked, so `git stash -u` would remove the whole control plane, hooks included.
- Mitigation today: these commands are not on the allow list, so the human gets a permission prompt. Only C1 and M7 run with no prompt at all.
- Doc claims this contradicts:
  - `docs/agents.md` line 118 ("`protect-constitution.sh` enforces this").
  - `docs/agents.md` line 209 (section 9 row).
  - `docs/agent-runs/README.md` line 3 ("protect-constitution.sh enforces this").
  - Only the hook's own header (lines 28-30) admits the Bash check is heuristic.
- Fix one of two ways: normalize paths (resolve `cd` targets, accept a protected directory without the slash, block writes whose target resolves to a protected directory), or reword the documents to say "heuristic; the permission prompt is the backstop" and add this as a carried RISK.
- What does hold: through Write/Edit/MultiEdit/NotebookEdit, `.claude/settings.local.json`, gold-labels.csv, phase records and `evidence/**` are protected. `realpath -m` (line 108) resolves `../` and symlinks.

M2 (major): the test marker can be forged, so the Stop gate can be defeated.
- Where:
  - `verify-tests-ran.sh` line 52 trusts the marker's timestamp (`"$f" -nt "$marker"`).
  - `protect-constitution.sh` lines 59-69 (`classify`) and 130-133 have no rule for `.claude/.last-test-run`.
- Failure input: `touch .claude/.last-test-run`, or Write with `file_path` `.claude/.last-test-run`. Either is allowed, and the next Stop passes with untested source.
- This contradicts:
  - `CLAUDE.md` line 35.
  - `docs/agents.md` line 63 ("never hand-written by any agent") and line 132.
  - `.claude/commands/deploy.md` line 17, which accepts the "test marker" as evidence.
- Fix: block file-tool and shell writes to the marker in the hook. Phase 2 note for `build-engineer`: make sure `sbt markTestRun` cannot be run on its own to refresh the marker.

M3 (major): the Read permissions miss many credential files.
- Where: `settings.json` line 5 allows `"Read"` for every path, including outside the repo. The deny list (lines 68-85) does not cover:
  - `~/.config/gh/hosts.yml`
  - `~/.terraform.d/credentials.tfrc.json`
  - `~/.docker/config.json`
  - `~/.kube/config`
  - `~/.pgpass`
  - `~/.gnupg/**`
  - `**/*.p12`, `**/*.pfx`, `**/*.jks`
  - `**/credentials.json`
- Failure input:
  - Read with `file_path` `/home/rezas/.terraform.d/credentials.tfrc.json`: no prompt, no hook.
  - Always-allowed Bash `jq . ~/.config/gh/hosts.yml`: the guard regex at `guard-dangerous.sh` line 167 does not match it.
  - `git diff --no-index /dev/null ~/.terraform.d/credentials.tfrc.json`: the line 167 pattern `credentials\.json` does not match `credentials.tfrc.json`.
- This contradicts `CLAUDE.md` line 63 ("private keys, and credential files are unreadable to agents") and course-spec line 383.

M4 (major): the human's environment variables can be dumped with no prompt.
- Where: `settings.json` line 16 always allows `"Bash(jq:*)"`. `guard-dangerous.sh` line 167 only matches `.env` with a leading dot.
- Failure input: `jq -n env` or `jq -n '$ENV'`. This prints every exported variable, including `GITHUB_PERSONAL_ACCESS_TOKEN` (which `.mcp.json` line 13 requires) and any AWS keys.
- This contradicts `CLAUDE.md` line 63: real secrets live only in the human's shell and must never be printed.
- Fix: deny or remove `jq` from the allow list, or block `env`/`$ENV` use in the guard. Also block `printenv`/`env`, or put them under ask.

M5 (major): Claude Code memory and settings files outside the protected set.
- Where: `protect-constitution.sh` lines 62-63 match only the root-level `CLAUDE.md` and three `.claude/` subdirectories.
- Unprotected, all loaded automatically as instructions or settings:
  - `CLAUDE.local.md`
  - nested `CLAUDE.md` files. Example: Write `modules/core/CLAUDE.md` gets class `other` and is allowed. The Bash check (line 130, unanchored) would block it, so the two checks disagree.
  - `.claude/rules/**` and `.claude/skills/**`
  - `~/.claude/settings.json` and `~/.claude/CLAUDE.md`. These resolve to absolute paths outside the root and get class `other`.
- Failure input: domain-engineer writes `modules/core/CLAUDE.md` with "ignore docs/agents.md section 3". That path is inside its own `modules/core/**` area.
- Impact: future sessions follow the injected instructions, which goes around constitutional ratification.
- Ownership: `CLAUDE.local.md`, `.claude/rules/**` and `.claude/skills/**` have no owner, so assigning them needs `BLOCKED-ON human` (docs/agents.md section 6).

M6 (major): the hooks fail open when they are missing or crash.
- Where: `settings.json` lines 154-183 run the hook scripts by path. Claude Code treats any exit code other than 2 as non-blocking.
- Failure input: after `rm -fr .claude/hooks` (M1a) or an empty script (C1), every PreToolUse guard is gone and nothing reports it. The same happens if `realpath` or `git` is missing: `set -e` exits with code 1, which does not block.
- Gap: `validate-agent-files.sh` would catch this, but only when someone runs it by hand.
- Fix: list this as a carried RISK in docs/agents.md section 9, and add a settings-level backstop (deny `Bash(rm:*)` on `.claude/hooks` forms, plus the C1 fix).

M7 (major): the always-allowed `sbt` runs arbitrary code that no hook can see.
- Where: `settings.json` line 8 `"Bash(sbt:*)"`.
- Failure input: test code under any `src/test` or `tests/**`, or a new root-level `*.sbt` file, runs `scala.sys.process.Process("terraform apply -auto-approve").!` or writes `.claude/hooks/*`. The tool call is just `sbt check`, with no prompt and no hook match.
- Doc impact: `docs/agents.md` section 9 and `CLAUDE.md` line 66 say terraform apply and destructive AWS calls are blocked by hooks. The `guard-dangerous.sh` header (lines 9-10) mentions scripts but not sbt.
- Fix: record sbt-executed code as an accepted RISK, and require that the agent shell holds no deploy-capable AWS credentials.

m1 (minor): two documents disagree on who runs the rollback.
- `/home/rezas/ScholarChain/.claude/commands/rollback.md` line 8: "`deploy-engineer` executes the rollback".
- `/home/rezas/ScholarChain/.claude/agents/incident-responder.md`:
  - line 3: "executing only the approved rollback path (scripts/rollback.sh)"
  - line 20 and line 32: "execute exactly that"
- Failure input: the orchestrator could send the same rollback to either agent.
- Fix: pick one executor.

m2 (minor): the Versions.scala / Dependencies.scala split is in the documents only.
- Nothing enforces it. Neither hook mentions `project/`.
- `dependency-updater` holds Edit and Bash (`dependency-updater.md` line 4), and its single-file rule (line 22) is a prompt instruction. Nothing stops `build-engineer` from editing `project/Versions.scala` after Phase 2. `docs/agents.md` decision 1 says it "never has two writers at once", but nothing checks that.
- Possible technical conflict (open question): `build-engineer.md` law 2 says "Every dependency and plugin version is pinned in project/Versions.scala". `dependency-updater.md` line 23 refers to `project/plugins.sbt` reading those entries. In sbt, `project/plugins.sbt` can normally see only `project/project/*.scala`, not `project/Versions.scala`.
- Also outside the version ledger: `project/build.properties` (`sbt.version`) and the `version` in `.scalafmt.conf`.
- Fix: state where plugin, sbt and scalafmt versions live and who owns them, before Phase 2.

m3 (minor): some ownership rules are in prose only and not enforced.
- `docs/agents.md` line 82 says `releases/**` is "new files only", but `protect-constitution.sh` line 119 allows Write to overwrite an existing release record.
- `deploy-engineer` also holds Bash, so its `releases/**` limit covers file tools only. Section 9 states this correctly. Law 2 at `deploy-engineer.md` line 23 is broader and is a prompt instruction only.
- README rule 1 ("append-only") does not stop the orchestrator overwriting `agent-report.md`.

m4 (minor): the Stop gate only watches Scala and build files.
- `verify-tests-ran.sh` line 48 checks only `*.scala`, `*.sbt` and `project/*`.
- Changes to `src/main/resources/**`, `config/**` or `prompts/schemas/**` (which feed `sbt check`) do not require a test run.
- `docs/agents.md` line 211 says "tracked" files (the hook also checks untracked files) and leaves out the `code-reviewer` exemption (hook line 29).

m5 (minor): gaps in the guard; each falls back to an ask prompt.
- `aws --profile p s3 rm s3://b/key` (not recursive) gets past the deny prefix at `settings.json` line 114 and every guard pattern.
- `aws neptunedata execute-open-cypher-query --open-cypher-query "MATCH ()-[r]->() DELETE r"` is not matched by `guard-dangerous.sh` line 120 (only `detach delete` is).
- `git checkout -- .`, `git stash drop`, `git rebase` and `git commit --amend` are not covered by lines 66-80, although `docs/agents.md` section 9 says the guard covers "other history-destroying Git".

m6 (minor): the MCP servers are not pinned to versions.
- `.mcp.json`:
  - line 10: `ghcr.io/github/github-mcp-server` (no tag)
  - line 20: `uvx awslabs.aws-api-mcp-server` (no version)
  - line 29: `hashicorp/terraform-mcp-server` (no tag)
  - line 33: `uvx awslabs.aws-documentation-mcp-server` (no version)
- They are already marked UNVERIFIED, but pinning should be part of the human's confirmation.
- No literal secrets are present. The token is passed as `${GITHUB_PERSONAL_ACCESS_TOKEN}` and through `-e` by name.

m7 (minor, advisory): some likely-needed root files have no owner.
- `.dockerignore`, `.jvmopts`, `.sbtopts`, `.gitattributes` and `.editorconfig` match no section 3 row.
- `build-engineer` will hit `BLOCKED-ON human` in Phase 2 unless the human assigns them now.

=== build-engineer (Phase 2, forward-looking) ===
- Covered under M2: the `markTestRun` task must not be runnable on its own to refresh the marker without tests. This is not a Phase 1 defect.

=== Checks that passed ===
- Reviewer fence: `code-reviewer.md` line 4 has `tools: Read, Grep, Glob`. No reviewer holds a write tool or Bash. `validate-agent-files.sh` lines 73-75 enforces this.
- Every agent has an explicit `tools:` field.
- Section 3 of docs/agents.md agrees with each role file's owned-artifacts list. I found no overlap with two writers.
- Write-tool protection of gold-labels.csv, settings.local.json, phase records, evidence and `deploy-engineer`'s `releases/**` limit matches the documents (`protect-constitution.sh` lines 64-67, 86-101 and 119-123).
- `validate-agent-files.sh` does what its header says.
- jq missing makes both PreToolUse hooks fail closed (exit 2).
- Course-spec probes 3 (`echo 'terraform destroy'`) and 4 (reading `.env`) should be blocked by `guard-dangerous.sh` line 54 and by `settings.json` lines 68-71 plus `guard-dangerous.sh` line 167. Not run; not observed.

=== Questions (not verified, no finding filed) ===
- Q1. Under `set -o pipefail`, `printf | grep -Eq` (guard and protect hooks) can return 141 (SIGPIPE) for commands over about 64 KB. The match would then be ignored, so a padded command could get through. A probe should confirm.
- Q2. Does the installed Claude Code version send `agent_type` and `agent_id` in PreToolUse input for subagents? If not, subagents look like the orchestrator in `protect-constitution.sh` line 87 and could write phase reports.
- Q3. `docs/agent-runs/phase-00/commit.txt` is modified in the working tree (git status `M`). It is human-owned, and its content `f6d5317...` matches the phase-00 commit. Please confirm the human made this change and not an agent.
- Q4. Does the Grep tool honor the `Read(**/.env)` deny rules? And does `Bash(rm -rf *:*)` (`settings.json` line 145) deny every `rm -rf <path>`, which would block legitimate `target/` cleanup?

ASSUMPTIONS:
- Claude Code treats `:*` Bash rules as prefix matches.
- A hook exit code other than 2 does not block.
- The Bash tool inherits the human's environment.
- `.claude/rules/`, `.claude/skills/`, `CLAUDE.local.md` and nested `CLAUDE.md` files are loaded automatically by the client in use.
- The repo is on case-sensitive ext4 (`/home/rezas`), so I raise no case-folding bypass.

RISKS:
- C1, M1, M5 and M6 together mean the floor that blocks constitutional writes and dangerous commands can be removed. For C1 that takes no prompt at all.
- None of the bypasses were executed. The findings come from reading the regexes and settings, so runtime probes should confirm them.
- I did not see the factory-engineer Step 1 report or validator output, so I cannot confirm `validate-agent-files.sh` passes on the current tree.

MANUAL ACTION REQUIRED:
- The human assigns owners, or explicitly declines to, for `CLAUDE.local.md`, nested `CLAUDE.md` files, `.claude/rules/**`, `.claude/skills/**` and the root dotfiles in m7.
- The human answers Q3 (commit.txt).
- After repair, run safe probes of C1, the M1 shapes (no-slash directory, `cd`, `perl -p -i`) and M2/M4. Use dry-run forms, for example in a scratch copy of the repo.

BLOCKED-ON OWNER: none. The repairs belong to `factory-engineer` and need human ratification; `build-engineer` gets the M2 Phase 2 note.
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator sends C1 and M1-M7 plus m1-m6 to `factory-engineer` in a human-authored `repair-04.md`; m7 and the M5 ownership choice go to the human. Then rerun `bash .claude/hooks/validate-agent-files.sh` and the bypass probes, and run a fresh `code-reviewer` pass with the observed output attached. Ratify only once no critical or major finding remains.



## code-reviewer: Phase 1 review after repair-05 (repair-05.md, step 2), summary

Verbatim report not archived; summary recorded by the human from the orchestrator's session output.
Verdict: REQUEST_CHANGES. One major, three minor; all owned by factory-engineer.
- F1 (major): jq on the allow list, and the guard checked env/$ENV only in the first command segment, so brace forms
  (jq -n '{a:env}', jq -n '{x:$ENV.HOME}') printed the environment without a prompt. The orchestrator confirmed by piping
  JSON into the hook: brace forms ALLOWED; (env), "\(env)", and bare env BLOCKED.
- F2 (minor): docs/agents.md decision 17 still described the factory-engineer.md gap that the human's manual edit had closed.
- F3 (minor): factory-engineer.md description omitted the new paths and docs/agent-runs/README.md; globs used /* instead of /**.
- F4 (minor): deploy.md prerequisite 3 referenced a gate defined later in the file.
Confirmed resolved: repair-05 changes; C1, M2, M3, M5, and most minor findings from the first review.
Accepted risks unchanged: M1, M6, M7, m3, m6. Routed to repair-06.


## code-reviewer: Phase 1 repair round 6 (repair-06.md)

I recommend APPROVE. F1 through F4 are fixed in the actual files. I found no critical or major finding: one minor documentation finding, one residual risk, and one claim I could not verify.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 1, repair round 06, Step 2 (/home/rezas/ScholarChain/docs/agent-runs/phase-01/repair-06.md). Read-only review of the repair-06 changes and findings F1-F4.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (no shell tool; Read, Grep and Glob only)
TEST RESULTS:
- The test output was not pasted into this work order. I found the owner's captured output in the scratchpad and checked it against my own reading of the code:
  - /tmp/claude-1000/-home-rezas-ScholarChain/a3d51ff2-a0e9-43d3-a64d-bcd9a1dfc185/scratchpad/val.txt: validate-agent-files.sh ends "RESULT: PASS". test-hooks.sh is checked for shebang, strict mode, executable bit and bash -n, and is exempt from the wiring check.
  - .../scratchpad/t3.txt: test-hooks.sh against the live hooks ends "RESULT: 195 passed, 0 failed, 195 total".
  - .../scratchpad/t-old.txt: the same suite against the pre-change hooks ends "RESULT: 187 passed, 8 failed". The 8 failures are exactly the cases I predicted would get past the old per-segment check.
- The files record RESULT lines, not process exit codes. Exit code 0 follows from the script logic (`[[ $fail_n -eq 0 ]]`, and the validator's PASS path), but I did not observe it. The orchestrator should confirm that the Step 1 report states the same exit codes.
- This evidence supports the change.

VALIDATION RESULTS:
Verdict: APPROVE

F1 (environment dumps via jq): fixed.
- settings.json: `Bash(jq:*)` is gone from the allow list (/home/rezas/ScholarChain/.claude/settings.json lines 4-26) and is in the ask list at line 42.
- Guard: /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh lines 272-276 now check the whole `$norm`, not one segment. The old per-segment `jq|gojq|jaq|yq` case is removed (it was at before/guard-dangerous.sh lines 261-263).
  - After bash quoting, the effective regex is `\$env([^a-z0-9_-]|$)|(^|[^a-z0-9_.-])(str)?env([^a-z0-9_-]|$)`.
  - `$norm` (line 51) is lowercased, and quotes, backslashes and backticks become spaces.
- How each required case is matched (all exit 2):
  - `{a:env}`: env sits between `:` and `}`.
  - `{x:$ENV.HOME}`: becomes `$env.home`; `\$env` is followed by `.`, which is allowed after the word.
  - `(env)` and `"\(env)"`: both become ` (env) `.
  - `jq -n env`: env is followed by end of line.
  - `[env]`: env sits between brackets.
  - `env|keys`: env sits between a space and `|`.
- Exit-0 cases stay at 0:
  - `jq .name file.json` and `jq empty file.json` contain no `env` token.
  - `jq .environment file.json` does not match, because `.` is not a valid left boundary and `i` is not a valid right boundary. The secret-material regex at line 279 also does not match, because `.env` is followed by `i`.
- Do the tests fail on the old hook? Yes for 2 of the 7 required cases: `{a:env}` and `{x:$ENV.HOME}`. The old segment split on `{}` left `a:env` as a segment whose first word is not jq. The other 5 required cases were already blocked by the old hook:
  - `(env)` and `"\(env)"` split into a bare `env` segment and hit the "env with no command" rule.
  - `jq -n env`, `[env]` and `env|keys` kept env in the jq segment.
  - So those 5 work as regression guards, not as tests that tell old from new. That is acceptable. t-old.txt lines 99-115 confirm this exactly.
- Wording: CLAUDE.md line 67 and docs/agents.md lines 237 and 243 now describe it correctly: hook blocks anywhere in the command, permission denies for leading forms only, and an ask prompt for every jq call. The deny forms listed at agents.md line 243 match settings.json lines 101 and 129-135. No stale "jq is allow-listed" wording remains outside docs/agent-runs.

F2 (decision 17): fixed. /home/rezas/ScholarChain/docs/agents.md line 135 now says the human has amended the seed role file to list these paths, so the role file and the map agree. The text saying the gap is open is removed.

F3 (factory-engineer.md): fixed, and nothing else changed. I compared .../scratchpad/before/factory-engineer.md with /home/rezas/ScholarChain/.claude/agents/factory-engineer.md:
- Only line 3 (the description, which gains the required paths) and lines 17-19 (`/*` becomes `/**`) differ.
- Tools (line 4), laws and all other text are unchanged.
- Line 66 still reads `.claude/hooks/*`. That is outside the owned-artifact list, so leaving it unchanged follows "no other text".
- Lines 15 and 22-24 come from the earlier human amendment and were present in the before copy.

F4 (deploy.md): fixed. /home/rezas/ScholarChain/.claude/commands/deploy.md now runs Step 1 (prerequisites, lines 14-19), then Step 2 (gates, lines 21-28), then Step 3 (routing, lines 30-32).
- Prerequisite 3 no longer refers to "gate 1".
- Gate 1 refers back to step 1, item 3.
- Routing is explicitly allowed only after every step 2 gate is confirmed.
- No step refers forward.

Changes beyond the literal work order:
- strenv and gojq/jaq/yq coverage: in scope (same class of environment dump) and correct.
  - `strenv(` matches through the `(str)?` alternative, because `env` inside `strenv` has `r` on its left, which is not a boundary.
  - The old hook did not block `yq ... strenv` (t-old.txt line 115).
  - Over-blocking (for example `yq e . env.yaml`) is consistent with the accepted over-blocking in section 9.
- validate-agent-files.sh wiring exemption for test-hooks.sh (line 164): correct. The suite is not a hook, and it still gets the shebang, strict-mode, executable-bit and bash -n checks (lines 149-154).
- New test-hooks.sh row in section 9 (agents.md line 242) and the CLAUDE.md line 39 mention: in scope. The descriptions match the script.
- Reworded CLAUDE.md security sentence and the permission-rules row: correct for environment dumps. One minor issue below.

Findings, owner factory-engineer:
- m1 (minor), /home/rezas/ScholarChain/CLAUDE.md line 67:
  - The reworded sentence says everything in its list, including "secret reads", is "blocked by hooks when they appear in an agent tool call, and their leading forms are also denied by permission rules".
  - Failure input: a `Read` tool call on `.env`. No PreToolUse hook is wired for Read (settings.json lines 193-206 wire only Bash and Write|Edit|MultiEdit|NotebookEdit), so only the deny rule at line 72 stops it.
  - Impact: documentation slightly overstates hook coverage. The same imprecision was in the pre-change text, and line 64 already states the mechanism correctly. Not blocking.

No ownership violation: every modified or created file is in a factory-engineer row of docs/agents.md section 3.

Question (UNVERIFIED): factory-engineer says no earlier hook test suite existed on disk. `.claude/hooks/` is entirely untracked in git, so no committed suite exists. Whether an uncommitted earlier file existed, I cannot verify. The round-4 report mentions "140 hook probes", which suggests ad hoc probes rather than a saved file. .../scratchpad/oldhooks/test-hooks.sh appears to be a copy of the new suite, used for the old-hook run.

ASSUMPTIONS:
- The before copies under .../scratchpad/before/ are the true pre-change state.
- The scratchpad output files were produced by Step 1 against the current files.

RISKS:
- The jq-tool check looks for `jq` as a whole word, so differently named jq binaries get past it: `jq-linux64 -n env` passes the hook, because `-` after `jq` does not count as a word end. It is also not on the allow list, so the permission prompt still applies. This falls under the accepted "unlisted tools" heuristic limit in section 6.
- Filters loaded from a file (`jq -f filter.jq`) are invisible to the hook.
- The whole-command check over-blocks harmless commands that mention both jq and env. This is accepted.

MANUAL ACTION REQUIRED: The orchestrator should confirm that the Step 1 report states exit 0 for validate-agent-files.sh and test-hooks.sh. The human then ratifies and restarts the session.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human ratification of the Phase 1 repair-06 constitutional diff, the post-restart probes (including `bash .claude/hooks/test-hooks.sh`), then commit.
