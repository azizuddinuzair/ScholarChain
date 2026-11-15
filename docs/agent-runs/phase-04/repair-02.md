# Phase 4 repair 02 (amendment 5)

## Findings addressed and owners

Source: `review-report.md`, "Repair 01: code-reviewer final report" (verdict REQUEST_CHANGES). Owner: factory-engineer.

- **C-R1 (critical, pre-existing at HEAD):** the backslash-newline continuation join is wrong for an escaped backslash and for a backslash inside a comment. `echo \\` then `printenv`, and `true #\` then `printenv`, both exit 0.
- **M-R1 (major, pre-existing at HEAD):** the environment-dump loop judges only the first word after a fixed prefix list. These all exit 0:
  - shell keywords: `if true; then printenv; fi`, `! printenv`, `eval set`;
  - a leading redirection: `2>/dev/null printenv`;
  - a prefix word with options: `command -p printenv`, `nice -n 5 printenv`;
  - an argument that is a redirection: `set > /tmp/e`, `env > /tmp/e`.
- **m-R1:** the `CLAUDE.md:74` secret-path wording reads as an exhaustive list.
- **m-R2:** the `CLAUDE.md:76` example still says "an owner's committed scripts".
- **m-R3:** no test would fail if the continuation code broke. This is moot after ruling 1.

## Human rulings

1. **C-R1.** Remove the backslash-before-line-break continuation join entirely; delete the `nl_src` substitutions.
   - Line-split segments split on every newline and every carriage return.
   - The newline-joined `$norm` segments are still checked too (factory-engineer assumption 1 is confirmed), so flags that span a continued line are still caught.
   - Update the hook header and the `docs/agents.md` section 9 newline bullet so they describe exactly this behavior. Note the rare accepted over-block: a continued line that begins with a dump word.
2. **M-R1.** Make one bounded attempt to fix it.
   - Before judging a segment's command word, skip:
     - leading shell reserved words and operators: `if then else elif fi do done while until ! { time`;
     - leading redirections, such as `2>/dev/null`, `>x`, `<x`, `&>x`, `2>&1`, and `> /tmp/e` (a bare operator followed by its file word);
     - the options and numeric or plain arguments of the prefix words `command`, `builtin`, `exec`, `nohup`, `time`, `nice`, `sudo`, `stdbuf`, and `timeout`. For example, in `nice -n 5`, `command -p`, `time -p`, and `timeout 5`, skip the option words and their argument.
   - `eval` makes the remaining words the command.
   - When judging the arguments of `set`, `env`, `printenv`, `export`, and `declare`, ignore redirection tokens and their file words, so `set > /tmp/e` counts as a bare `set`.
   - Tests in both directions:
     - **Must block:** every M-R1 input listed above, plus `then printenv` and `timeout 5 printenv`.
     - **Must allow:** `if [ -f build.sbt ]; then sbt check; fi`, `nice -n 5 sbt check`, `time sbt check`, `command -v sbt`, `env FOO=1 sbt check`, `/usr/bin/env python3 datasets/scripts/lib/validate_manifest.py`, `2>/dev/null ls`, `set -e`, `while read -r line; do echo "$line"; done < file.txt`.
   - Any M-R1 case that cannot be closed without breaking a must-allow case becomes a test labelled KNOWN-GAP (expected exit 0), with a sentence about it in section 9.
3. **m-R1.** In the guard rule, say that the secret or credential paths include, but are not limited to, those covered by the secret-material rule and the `.claude/settings.json` deny rules. Point to the sentence in "Security and cloud invariants" about unlisted credential locations.
4. **m-R2.** Change "an owner's committed scripts writing their documented outputs" to "an owner's scripts as they exist in the working tree, run for their documented purpose".
5. **C-R1 regression tests.** Add, expecting exit 2:
   - `echo \\` newline `printenv`;
   - `true #\` newline `printenv`;
   - `ls \` newline `env`;
   - `echo \` CR LF `printenv`.
6. **Not required:** running the new tests against the HEAD hook. Record in the report that it was not done.
7. **Pre-declared fallback.** If the code-reviewer finds a critical finding in the new M-R1 code itself, factory-engineer reverts only the M-R1 code and its tests to the repair-01 state and records every M-R1 input as a KNOWN-GAP test. The human then ratifies. No further hook-parsing repair round follows.

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 4, repair 02. Do not perform specialist work inline.

Run the steps below in order, each to completion before the next starts.

After each step, append the agent's complete final report, verbatim:
- Step 1 (and step 3, if it runs) go to `docs/agent-runs/phase-04/agent-report.md`, under `Repair 02 step N: <agent> final report, <date>`.
- Step 2 goes to `docs/agent-runs/phase-04/review-report.md`, under `Repair 02: code-reviewer final report, <date>`.

Write reports with the Edit or Write tool only.

Paste the work order, the GUARD RULE, the EDIT RULE, the human rulings above, and the cited findings **in full**. Never substitute a file reference or a summary for them, and add no commentary of your own.

Stop if step 1 returns `FAILED` or `BLOCKED-ON`.

**Step 3 runs only if** step 2's verdict is REQUEST_CHANGES with a critical finding located in the new M-R1 code. If so, run step 3 (the ruling 7 fallback) with factory-engineer, then stop. Do not run another review.

When done, present:
- every STATUS line and the verdict;
- the complete `git diff` of every changed constitutional file against the last commit, with no elided lines;
- the hook-test counts at the last commit and after;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

> GUARD RULE: If a hook or permission rule blocks a command, do not achieve that command's purpose by any other route. That includes a different command, a different pattern, a script file you write and then run, another tool, or splitting the work. The only permitted alternative is reading a file with the Read, Grep, or Glob tool. That alternative never applies to secret or credential files. Otherwise stop and return `BLOCKED-ON human`, quoting the blocked command and the hook message. Any other workaround is a reportable incident.

> EDIT RULE: Create and change files only with the Edit or Write tool, including scratch files. Never create or edit a file with shell heredocs, `python3`, `sed`, `awk`, `tee`, redirection, or any script.

---

### STEP 1: FACTORY-ENGINEER

GUARD RULE and EDIT RULE: [orchestrator pastes both verbatim]

Use the factory-engineer agent to apply rulings 1 to 6 to the uncommitted amendment 5 working tree. The orchestrator pastes the rulings and the code-reviewer's C-R1, M-R1, m-R1, m-R2, and m-R3 findings in full below.

The files you may change are `CLAUDE.md`, `docs/agents.md`, `.claude/hooks/guard-dangerous.sh`, and `.claude/hooks/test-hooks.sh`. Do not touch `.claude/settings.json`.

Run and quote:
- `bash .claude/hooks/test-hooks.sh`, with full counts and every new test with its result;
- `bash .claude/hooks/validate-agent-files.sh`;
- `bash -n` on both changed hooks;
- `git diff --quiet -- .claude/settings.json; echo $?`;
- `git diff --stat`.

Report with the section 10 contract, including the complete `git diff` of every changed file with no elided lines, and a list of every M-R1 input marked closed or KNOWN-GAP.

### STEP 2: CODE-REVIEWER

Use the code-reviewer agent to perform an adversarial read-only review of the repair-02 changes. The orchestrator pastes the step 1 report, the human rulings, and the C-R1 and M-R1 findings in full below.

Verify every candidate finding against the actual files before reporting it. Check:
1. **C-R1.** No continuation join remains. Try to construct any line-break form (`\n`, `\r`, `\r\n`, an odd or even run of backslashes, a backslash inside a comment) that reaches a dump or secret read unblocked. Any such input is critical.
2. **M-R1.** For the new prefix, keyword, and redirection logic, try to construct a real environment dump or secret read that it lets through, and that HEAD blocked or that the rulings require blocked. Any such input is critical; state whether it lies in the new M-R1 code. Also confirm every must-allow case passes and every KNOWN-GAP is labelled and documented.
3. **Wording.** m-R1 and m-R2 are precise. Section 9 and the hook header describe exactly what is implemented.
4. **Nothing else changed.** The secret-material regex is still byte-identical to HEAD, and `.claude/settings.json` is unchanged. The counts went up.

For each finding give severity, file and line, failure input, impact, owner, and whether it lies in the new M-R1 code. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

### STEP 3: FACTORY-ENGINEER (ruling 7 fallback; run only under the condition above)

GUARD RULE and EDIT RULE: [orchestrator pastes both verbatim]

Use the factory-engineer agent to apply ruling 7. The orchestrator pastes the step 2 critical finding in full below.

1. Revert only the M-R1 code and its tests to the repair-01 state.
2. Add every M-R1 input as a KNOWN-GAP test (expected exit 0).
3. Update section 9 to document the known gaps.
4. Keep the C-R1, m-R1, and m-R2 changes.

Run and quote the same validation commands as step 1. Report with the full `git diff`.

## Rerun evidence

(Appended by the human after the repair run.)
## Rerun evidence (appended 2026-11-14)
Step 1 factory-engineer: COMPLETE (C-R1 fixed by removing the continuation join; M-R1 bounded
fix; m-R1, m-R2 wording; 308/0/308). Step 2 code-reviewer: REQUEST_CHANGES (CR-1, CR-2 critical in
the new M-R1 code; MA-1 to MA-3, mi-1, mi-2). Step 3 factory-engineer (ruling 7 fallback):
COMPLETE. M-R1 code reverted; 31 KNOWN-GAP tests added. Orchestrator-observed: test-hooks.sh
304/0/304, validate-agent-files.sh PASS, .claude/settings.json unchanged.
Post-restart verification: see human-gate.md.
