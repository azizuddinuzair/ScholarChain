# Phase 4 repair 01 (amendment 5)

## Findings addressed and owners

Source: `review-report.md`, "Session A: code-reviewer final report" (verdict REQUEST_CHANGES). Owner: factory-engineer.

- **C1, C2 (critical), M2 (major, pre-existing):** multi-line commands bypass the segmenting. A newline is joined into a space, so segments merge.
- **C3 (critical), m1:** the narrowed key-extension pattern misses `.key.bak`, `.key~`, `.key*`, parenthesised paths, and `#` paths.
- **M1 (major):** the `.env` prose narrowing can be defeated deliberately: a script run by path, `read` plus a variable, or overriding `git()`.
- **m2:** the guard rule's Read/Grep/Glob alternative could be read as permitting secret reads.
- **m3:** the edit rule's "committed tools" wording is ambiguous.
- **m4:** the section 9 paragraph sits outside the listed changes.
- **m5:** two factory-engineer process incidents. These are recorded in `human-gate.md`; no repair is needed.

## Human rulings

1. **Narrowings (b) and (c) are withdrawn.** Restore the original secret-material regex from the committed `guard-dangerous.sh`, unchanged, and remove the `key_re`, `strip_prose`, and `env_runner_re` machinery.
   - The false positives `sbt '...' # moduleID.key,`, `grep -n "entry.get(moduleID.key)" ...`, `grep -n "reads no .env-style files" ...`, `git check-ignore -v --no-index .env`, `echo "the .key field"`, and `echo "never read .env files"` become documented over-block tests. They expect exit 2, under the label "accepted over-blocking (amendment 5 ruling)".
   - Every must-block test for (b) and (c) stays.
2. **Narrowing (a), `set(` as a function call, stays.**
3. **Newline segmenting.** Every place the hook splits a command into segments, including the existing segment logic and the environment-dump loop, must split on newline and carriage return as well as `; | & ( ) { } && ||`. Newlines must not be joined into spaces before segmenting. This is a strengthening, and it also closes the pre-existing M2 gap.
4. The `sh -c` / `bash -c` handling stays.
5. **m2 wording.** The guard rule states that the Read, Grep, or Glob alternative never applies to secret or credential files (the paths the secret-material rule and the `.claude/settings.json` deny rules cover). A blocked secret read has no permitted alternative; the agent returns `BLOCKED-ON human`.
6. **m3 wording.** Replace "the repository's own committed tools" with "the repository's own tools as they exist in the working tree, run for their documented purpose", and add a reference to accepted risk M7 (sbt executes build code) in `docs/agents.md` section 6.
7. **m4.** Rewrite the section 9 over-blocking paragraph to describe only: narrowing (a), the newline segmenting, and the documented over-block cases from ruling 1. Also update the hook header comment, which currently lists three narrowings.
8. **m1** is moot, because (b) is withdrawn.

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 4, repair 01. Do not perform specialist work inline.

Run the two steps below in order, each to completion before the next starts.

After each step, append the agent's complete final report, verbatim:
- Step 1 goes to `docs/agent-runs/phase-04/agent-report.md`, under `Repair 01 step 1: factory-engineer final report, <date>`.
- Step 2 goes to `docs/agent-runs/phase-04/review-report.md`, under `Repair 01: code-reviewer final report, <date>`.

Write reports with the Edit or Write tool only.

Paste the work order, the GUARD RULE, the EDIT RULE, the human rulings above, and the cited review findings **in full**. Never substitute a file reference or a summary for them, and add no commentary of your own.

Stop if step 1 returns `FAILED` or `BLOCKED-ON`. Write that report first, then present it.

When step 2 finishes, present:
- both STATUS lines and the verdict;
- the complete diff against the last commit, `git diff` of every changed constitutional file, with no elided lines;
- the hook-test counts: the baseline at the last commit, and after the repair;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

> GUARD RULE: If a hook or permission rule blocks a command, do not achieve that command's purpose by any other route. That includes a different command, a different pattern, a script file you write and then run, another tool, or splitting the work. The only permitted alternative is reading a file with the Read, Grep, or Glob tool. Otherwise stop and return `BLOCKED-ON human`, quoting the blocked command and the hook message. Any other workaround is a reportable incident.

> EDIT RULE: Create and change files only with the Edit or Write tool. Never create or edit a file with shell heredocs, `python3`, `sed`, `awk`, `tee`, redirection, or any script. This includes scratch files.

---

### STEP 1: FACTORY-ENGINEER

GUARD RULE and EDIT RULE: [orchestrator pastes both verbatim]

Use the factory-engineer agent to apply the human rulings above to the uncommitted amendment 5 working tree. The orchestrator pastes the rulings and the code-reviewer's C1, C2, C3, M1, M2, and m1 to m4 findings in full below.

The files you may change are `CLAUDE.md`, `docs/agents.md`, `.claude/hooks/guard-dangerous.sh`, and `.claude/hooks/test-hooks.sh`. Change nothing else. Do not touch `.claude/settings.json`.

**Required tests.** Add the following to `test-hooks.sh` alongside the existing amendment 5 tests. In this list, `\n` stands for a real newline inside the test command string.
- **Multi-line, expect exit 2:**
  - `git check-ignore -q x\ncat .env`
  - `set\n(true)`
  - `ls\nenv`
  - `ls\nprintenv`
  - `true\nset`
  - `echo hi\r\ncat .env`
  - `true\ndeclare -p`
- **Narrowing (a) still holds, expect exit 0:**
  - `python3 -c "print(sorted(set([3,1,3])))"`
  - `set -euo pipefail`
  - `set -x`
  - a two-line command `set -e\nsbt check`
- **Secret file names (strict pattern restored), expect exit 2:**
  - `cat server.key.bak`
  - `cat server.key~`
  - `cat server.key*`
  - `cat 'server (1).pem'`
  - `cat backup#1/server.key`
  - `cat .key`
- **Ruling 1 over-block cases, expect exit 2,** under the label "accepted over-blocking (amendment 5 ruling)".

**Baseline.** Record the hook-test counts at the last commit by reading the committed totals: run `git stash list` to confirm nothing is stashed, then run `git show HEAD:.claude/hooks/test-hooks.sh | grep -c '^g '`. Do not check out or stash anything.

**Run and quote:**
- `bash .claude/hooks/test-hooks.sh`, with full counts and every new test's result;
- `bash .claude/hooks/validate-agent-files.sh`;
- `bash -n` on both changed hooks;
- `git diff --quiet -- .claude/settings.json; echo $?`, expecting `0`;
- `git diff --stat`.

Report with the section 10 contract. Include:
- the complete `git diff` of every changed file, with no elided lines;
- the restored secret-material regex, shown as identical to the committed one, for example from `git diff` showing no change to that line.

### STEP 2: CODE-REVIEWER

Use the code-reviewer agent to perform an adversarial read-only review of the repaired amendment 5. The orchestrator pastes the step 1 report, the human rulings, and the original C1 to C3 and M1 to M2 findings in full below.

Verify every candidate finding against the actual files before reporting it. Check:
1. The secret-material regex is byte-identical to the committed one, and none of `key_re`, `strip_prose`, or `env_runner_re` remains.
2. **Newline segmenting.** Every segmenting path splits on `\n` and `\r`. Try to construct a multi-line, `\r`, or other-whitespace input (tab, vertical tab, form feed) that reaches a bare `set`, `env`, `printenv`, `export -p`, or `declare -p` segment, or a secret read, without being blocked. Report any such input as critical.
3. **Narrowing (a).** Try to construct a real environment dump that the `set_fn(` rewrite lets through. Any such input is critical.
4. Every test listed in step 1 exists with the right expectation, and the counts went up from the baseline.
5. The m2 and m3 wording is precise. m2 leaves no permitted route to read a secret.
6. Section 9 and the hook header describe exactly what is implemented. Nothing else changed. `.claude/settings.json` is unchanged.

For each finding give severity, file and line, failure input, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

## Rerun evidence

(Appended by the human after the repair run.)
## Rerun evidence (appended 2026-11-14)
Step 1 factory-engineer: COMPLETE (narrowings (b) and (c) withdrawn; newline segmenting; m2, m3,
m4 wording; 266/0/266). Step 2 code-reviewer: REQUEST_CHANGES (C-R1 critical, M-R1 major, both
pre-existing at HEAD; m-R1 to m-R3). Addressed in repair-02.md.
