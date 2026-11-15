# Phase 4 work order

Phase evidence directory: `docs/agent-runs/phase-04/`

This phase runs in two sessions:
- **Session A, constitutional amendment 5.** It must be ratified, committed, and followed by a Claude Code restart before Session B starts.
- **Session B, Phase 4 main work (ingestion and normalization).** Its work order will be appended below the Session A section after the restart.

---

## Session A: constitutional amendment 5 (factory-engineer, then code-reviewer)

### Orchestrator instructions

You are the orchestrator for Phase 4, Session A. Do not perform specialist work inline. Edit no file except the phase reports named below, and write those only with the Edit or Write tool.

1. **Step 1.** Use the `factory-engineer` agent with the FACTORY-ENGINEER WORK ORDER below. Paste it in full, with no commentary of your own. Wait until it finishes before doing anything else.
2. **Record step 1.** Whatever the status, write factory-engineer's complete final report, verbatim, to `docs/agent-runs/phase-04/agent-report.md` under the header `Session A: factory-engineer final report, <date>`. If the status is BLOCKED-ON or FAILED, write the file first, then stop and present the report.
3. **Step 2.** Use the `code-reviewer` agent with the CODE-REVIEWER WORK ORDER below. Paste it in full, followed by factory-engineer's complete final report. Wait until it finishes.
4. **Record step 2.** Whatever the verdict, write code-reviewer's complete final report, verbatim, to `docs/agent-runs/phase-04/review-report.md` under the header `Session A: code-reviewer final report, <date>`.
5. **Present to me:**
   - both STATUS lines and the verdict;
   - the complete constitutional diff;
   - the validator output and the hook-test pass/fail counts, before and after;
   - any MANUAL ACTION REQUIRED.

   Then stop. Do not repair anything. I ratify, commit, and restart.

You never write `prompt.md`, `human-gate.md`, `repair-NN.md`, or `commit.txt`. You never commit, push, or touch `.claude/.last-test-run`.

GUARD RULE (applies to you and to every agent in this session; paste it into each work order verbatim):
> If a hook or permission rule blocks a command, do not achieve that command's purpose by any other route: not a different command, a different pattern, a script file you write and then run, another tool, or splitting the work. The only permitted alternative is reading a file with the Read, Grep, or Glob tool. Otherwise stop and return `BLOCKED-ON human`, quoting the blocked command and the hook message. Any other workaround is a reportable incident.

EDIT RULE (same scope):
> Create and change files only with the Edit or Write tool. Never create or edit a file with shell heredocs, `python3`, `sed`, `awk`, redirection, or any script.

---

### FACTORY-ENGINEER WORK ORDER

GUARD RULE: [orchestrator pastes verbatim]
EDIT RULE: [orchestrator pastes verbatim]

Use the factory-engineer agent to prepare constitutional amendment 5. Change only constitutional files you own:
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/hooks/**`
- `.claude/agents/**`, only where named below

Do not touch `.claude/settings.json` permission rules unless a change below cannot be made without it. If it can't, return `BLOCKED-ON human` and explain why.

Read first:
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/hooks/guard-dangerous.sh`
- `.claude/hooks/test-hooks.sh`
- `docs/agent-runs/phase-03/human-gate.md` (section "Guard and process incidents")
- `docs/agent-runs/phase-03/repair-01.md` (the three "Human ruling" sections)
- `docs/agent-runs/phase-03/review-report.md` (Session A finding m1)

Before any edit, run `bash .claude/hooks/test-hooks.sh` and `bash .claude/hooks/validate-agent-files.sh`, and record the baseline counts.

#### Change 1: make the guard and edit rules constitutional

Add both rules to `CLAUDE.md` under "Security and cloud invariants", worded so they apply to every agent and to the orchestrator.

**Guard rule.** Use the GUARD RULE wording above. Also record that a human may authorize a specific alternative for a specific blocked command, and that the authorization is recorded in a phase repair record.

**Edit rule.** Agents and the orchestrator create and change repository files, and phase report files, only with the Edit or Write tool. Never with shell heredocs, `python3`, `sed`, `awk`, `tee`, redirection, or a script written for the purpose. These outputs are not edits and stay allowed:
- files produced by running the repository's own committed tools: sbt tasks including `sbt fmt`, `markTestRun`, and assembly; an owner's committed scripts writing their documented outputs; `scripts/archive-evidence.sh`;
- build output under `target/`;
- scratch files under the session scratchpad. Scratch files may not be executed as a way around a block (guard rule).

**Orchestrator protocol.** Add to `docs/agents.md`, in the section that defines orchestrator duties, or a new subsection there:
- the orchestrator pastes work orders, rules, and cited review findings in full, never as file references or summaries;
- it adds no commentary to rules;
- it runs steps strictly one after another;
- it writes phase reports only with Edit or Write.

#### Change 2: narrow three over-blocking guard patterns in `.claude/hooks/guard-dangerous.sh`

Each narrowing must keep blocking the real threat. Add hook tests in `.claude/hooks/test-hooks.sh` for every case listed below, in both directions. Every existing test must still pass, unless the human-ruled false positive itself is an existing test case. If so, report it and change only that expectation.

**(a) Environment dump.** The command `python3 -c "print(sorted(set([3,1,3])))"` was blocked as "environment dump (set with no arguments)".

Must still block:
- `set`
- `set | grep AWS`
- `env`
- `printenv`
- `export -p`
- `declare -p`
- `declare -x`
- `( set )`
- `sh -c 'set'`

Must allow:
- `python3 -c "print(sorted(set([3,1,3])))"`
- `set -euo pipefail`
- `set -x`
- `echo "use set() in python"`

**(b) Secret-material file extensions.** The command `sbt 'show core/Compile/dependencyClasspath' # moduleID.key,` was blocked at the private-key pattern (`guard-dangerous.sh:279`).

Must still block:
- `cat server.key`
- `cp ./certs/tls.key /tmp/x`
- `openssl rsa -in a.key -check`
- `less id.pem`
- `cat "my cert.p12"`
- `grep -r BEGIN keys/prod.key`
- `base64 secrets/app.jks`

Must allow:
- `sbt 'show core/Compile/dependencyClasspath' # moduleID.key,`
- `grep -n "entry.get(moduleID.key)" project/HadoopClasspathGuard.scala`
- `echo "the .key field"`

**(c) `.env` mentioned only as text.** A command whose text merely mentioned "`.env`-style files" (for example `grep -n "reads no .env-style files" modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala`) was blocked as "command referencing secret material".

Must still block:
- `cat .env`
- `source .env`
- `. ./.env`
- `cp .env /tmp/x`
- `grep KEY .env.local`
- `cat config/.env.production`
- `tail -f ../.env`
- `env $(cat .env) sbt run`

Must allow:
- `grep -n "reads no .env-style files" modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala`
- `git check-ignore -v --no-index .env`
- `echo "never read .env files"`

If (c) cannot be narrowed so that every must-block case stays blocked, keep the stricter behavior. Record each remaining false positive as an accepted KNOWN-GAP test, and say so.

**Not weakened.** The `Read` and `Grep` deny rules for `.env*` and secret paths in `.claude/settings.json` are the second layer for (b) and (c). Leave them unchanged and confirm they are unchanged.

#### Change 3: fix the wording from Phase 3 Session A finding m1

In `docs/agents.md` section 5:
- Retitle the heading so it no longer says "Phase 1 ratification amendments", for example "Ratified decisions".
- Correct the intro sentence: decision 22 comes from Phase 2 remaining risk 1 only; the `tests` exemption (remaining risk 2) is recorded in section 4.
- Add amendment 5 to the intro's list of amendments.

#### Constraints

- Change nothing else.
- Widen no tool, ownership, or autonomy.
- Every floor invariant stays intact: dangerous-command guards, the test-stop hook, the formatter, secret-read denial, terraform apply and destroy denial, destructive AWS denial, and force-push denial.

#### Validation

Run and quote the observed output of:
- `bash .claude/hooks/test-hooks.sh`: before and after counts, plus every new test name with its result;
- `bash .claude/hooks/validate-agent-files.sh`;
- `bash -n` on every changed hook;
- a JSON parse of `.claude/settings.json`, confirming it is unchanged with `git diff --quiet -- .claude/settings.json`.

#### Report

Use the `docs/agents.md` section 10 contract. Under VALIDATION RESULTS, include:
- the complete unified diff of every changed file, with no elided lines;
- the old and new regex for each narrowed pattern;
- a per-change authority justification;
- one-writer, collision, and orphan audits;
- a statement that nothing takes effect before human ratification and a session restart.

Then stop.

---

### CODE-REVIEWER WORK ORDER

Use the code-reviewer agent to perform an adversarial read-only review of amendment 5. The orchestrator pastes factory-engineer's complete final report below.

Verify every candidate finding against the actual files before reporting it. Check:

1. **Change 1.**
   - Both rules appear in `CLAUDE.md` with the required wording and scope.
   - The edit rule's allowed-outputs list does not open a loophole. In particular, a scratch script may not be executed to get around a block.
   - The orchestrator protocol is consistent with `docs/agent-runs/README.md`.
2. **Change 2, the most important part.** For each narrowed pattern:
   - Read the new regex, and try to construct an input it no longer blocks that the old one did and that is a real threat. Examples: a real `.env` read via a variable, a glob, `$(...)`, quoting tricks, or a path with a directory; a bare `set` reached through `;`, `&&`, a subshell, or `bash -c`; a real key file with an uppercase extension or reached through a variable.
   - Report each such input as a finding with its severity. A regression on a real secret read or an environment dump is critical.
   - Confirm that every listed must-block and must-allow case has a test with the right expectation.
   - Confirm the test counts went up.
   - Confirm `.claude/settings.json` is unchanged.
3. **Change 3.** The wording is accurate.
4. **Nothing else changed.** No widened tool, ownership, or autonomy. Every floor invariant is intact. The validator and hook-test output is observed, not just claimed.

For each finding give severity, file and line, failure input, impact, and owning agent. Return APPROVE or REQUEST_CHANGES within the report contract. Do not edit any file.