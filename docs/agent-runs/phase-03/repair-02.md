# Phase 3 repair 02

## Findings addressed and owners

Source: `review-report.md`, "Repair 01: code-reviewer final report" (verdict REQUEST_CHANGES, all minor).

- **dataset-engineer, R1:** text presented as verbatim quotes, with no recorded source and no UNVERIFIED mark.
  - `datasets/LICENSES.md` lines 17, 23, and 27.
  - `datasets/dataset-manifest.yaml` lines 207 and 249.
  - The "®" is missing from "ORCID® service mark".
- **domain-engineer, Q1/Q2:**
  - The config loader's Scaladoc claims it refuses URL and classpath includes.
  - An include such as `include "http://host/x.conf"`, or a missing sibling file that falls back to a classpath lookup, may get through.

Recorded without repair (see `human-gate.md`):
- R2: `wc -l` run through Bash after a block. Minor incident (d), harmless.
- Q3: the step 1 "no heredocs" authorization was scoped to that step. The Edit/Write-only rule has applied to every agent since the step 3 ruling in `repair-01.md`.
- Carried risks:
  - no committed tests for the `--full` logic or `PlatformPinGuard`;
  - unminimised personal data in ignored local paths under `datasets/downloads/`.

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 3, repair 02. Do not perform specialist work inline.

Run the three steps below in order, each to completion before the next starts.

After each step, append the agent's complete final report, verbatim, under a new dated header:
- Steps 1 and 2 go to `docs/agent-runs/phase-03/agent-report.md`, under `Repair 02 step N: <agent> final report, <date>`.
- Step 3 goes to `docs/agent-runs/phase-03/review-report.md`, under `Repair 02: code-reviewer final report, <date>`.

Write reports with the Edit or Write tool only.

Paste each step's work order, the GUARD RULE, the EDIT RULE, and the cited findings **in full**. Never substitute a file reference or a summary for them, and add no commentary of your own.

Stop if any step returns `FAILED` or `BLOCKED-ON`. Write that report first, then present it to me.

When step 3 finishes, present:
- every STATUS line and the verdict;
- findings by owner;
- the final observed `sbt check`;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

> GUARD RULE: If a hook or permission rule blocks a command, do not achieve that command's purpose by any other route. That includes a different command, a different pattern, a script file you write and then run, another tool, or splitting the work. The only permitted alternative is reading a file with the Read, Grep, or Glob tool. Otherwise stop and return `BLOCKED-ON human`, quoting the blocked command and the hook message. Any other workaround is a reportable incident.

> EDIT RULE: Create and change files only with the Edit or Write tool. Never create or edit a file with shell heredocs, `python3`, `sed`, `awk`, redirection, or any script.

---

### STEP 1: DATASET-ENGINEER

Use the dataset-engineer agent to repair finding R1. The orchestrator pastes the code-reviewer's R1 finding in full below.

GUARD RULE and EDIT RULE: [orchestrator pastes both verbatim]

**For each text the reviewer listed, do exactly one of these:**
- **(a) Quote it.** Fetch the official source in this run. Quote the text exactly as published, including symbols such as "®". Record the URL and fetch date: in your report, and next to the quote in the file, in the same style as your other sourced quotes.
- **(b) Mark it.** Leave the text and mark it `UNVERIFIED: <reason>`.
- **(c) Remove it.** If you remove it, make sure no remaining sentence depends on it.

The listed texts are:
- the ORCID waiver sentence;
- the "junk mail … pyramid schemes" sentence;
- figshare's "all public data in the ORCID Registry";
- the OpenAlex "because it is derived from publisher abstracts" claim, at `LICENSES.md:17`;
- the ORCID service mark wording (restore the "®").

**Then search both files for any other text presented as a quotation that lacks a recorded source, and apply the same rule.**

Run, and quote the output of, each of these:
- `bash datasets/scripts/validate-manifest.sh`
- `git status --short datasets`
- `sbt check`, last.

### STEP 2: DOMAIN-ENGINEER

Use the domain-engineer agent to resolve questions Q1 and Q2 about the config loader. The orchestrator pastes the code-reviewer's Q1 and Q2 in full below.

GUARD RULE and EDIT RULE: [orchestrator pastes both verbatim]

**1. Make the loader refuse URL and classpath includes by construction.**
- Use a custom `ConfigIncluder` (or an equivalent mechanism) in the loader's parse options, so that only file includes resolved relative to the including file and ending in `.conf` are ever read.
- `include url(...)`, `include classpath(...)`, any include name that contains a URL scheme, and any include whose file does not exist all fail with an actionable error. None of them falls back to a classpath or URL lookup.

**2. Add tests that fail on the old behaviour:**
- `include "http://127.0.0.1:9/x.conf"` is refused before any network access;
- `include url("...")` is refused;
- `include classpath("x.conf")` is refused;
- an include whose file does not exist is refused, even when a resource with that name exists on the test classpath.

**3. Fall back honestly if refusal can't be guaranteed.** If a case cannot be refused reliably, do not claim it: correct the Scaladoc to say exactly what is refused, and report the limit.

Run `sbt check` last and quote it verbatim, with test counts.

### STEP 3: CODE-REVIEWER

Use the code-reviewer agent to perform a read-only review limited to the repair-02 changes. The orchestrator pastes the step 1 and 2 reports in full below.

Verify every candidate finding against the actual files before reporting it. Check:
1. **R1:** every text in both dataset files that is presented as a quotation has a recorded URL and fetch date, an UNVERIFIED mark, or has been removed. No new unsourced fact was added.
2. **Q1/Q2:** URL, classpath, scheme-named, and missing-file includes are refused by construction. The tests would fail on the old code. The Scaladoc matches the behaviour.
3. **Process:** the edits used Edit or Write only. No blocked command was worked around. Ownership is respected. `sbt check` is quoted verbatim.

For each finding give severity, file and line, failure input, impact, and owner. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

## Rerun evidence

(Appended by the human after the repair run.)

## Rerun evidence (appended 2026-11-12)
- Step 1 dataset-engineer: COMPLETE. R1 repaired: four texts quoted with URL and fetch time, the
  "®" restored, the OpenAlex "publisher abstracts" claim removed.
- Step 2 domain-engineer: COMPLETE. Q1/Q2 confirmed as real and closed by construction: the
  loader never delegates to the default includer. 6 new tests; sbt check 85/85.
- Step 3 code-reviewer: APPROVE. Minor m1 and questions Q-a, Q-b, Q-c are dispositioned in
  human-gate.md.
- Human-run evidence: sbt-check-human.log (sbt clean check), validate-manifest-human.log.
