# Phase evidence records

This directory holds the evidence trail for every ScholarChain phase. This README is constitutional and owned by `factory-engineer`. Everything under `docs/agent-runs/phase-*/` is evidence. No subagent writes or rewrites it. The main-thread orchestrator may write only `agent-report.md`, `review-report.md`, and `test-report.md`. Every other file, including `prompt.md`, `human-gate.md`, `commit.txt`, and `repair-NN.md`, is human-owned and written only by the human. For file-writing tools (Write, Edit, MultiEdit, NotebookEdit), `.claude/hooks/protect-constitution.sh` enforces this. Its check of shell commands is heuristic: it matches command text, so indirection such as `cd`, globs, variables, or symlinks can bypass it. The permission prompt and human review of the phase diff are the second layer (accepted risk, `docs/agents.md` section 6).

## Layout

```text
docs/agent-runs/
  README.md
  phase-NN/            two-digit phase number, 00 through 17
    prompt.md
    agent-report.md
    review-report.md
    test-report.md
    human-gate.md
    repair-NN.md
    commit.txt
```

## Files

| File | Required | Content | Written by |
|---|---|---|---|
| `prompt.md` | always | The exact work order the human gave the orchestrator, verbatim. | human |
| `agent-report.md` | always | The owning agent's final report, verbatim, using the standard report contract (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE). When a phase uses several agents in separate work orders, keep one section per agent, in invocation order. | orchestrator assembles; human accepts |
| `review-report.md` | when the phase requires review | The `code-reviewer` final report: APPROVE or REQUEST_CHANGES, findings with severity, file and line, failure input, impact, and owning agent. | orchestrator assembles; human accepts |
| `test-report.md` | when the phase requires tests | Exact test commands, exact pass, fail, and skip counts, and deterministic command output from the owner or `test-engineer`. | orchestrator assembles; human accepts |
| `human-gate.md` | always | Date, reviewer, owning agent, what was reviewed, gate checklist, repairs, decision (ACCEPTED or REJECTED), manual changes, remaining risks, and a ratification statement. | human only |
| `repair-NN.md` | per repair round | Two-digit round number. The repair work order, the findings it addresses with their owners, and the rerun evidence. | human only (the orchestrator presents rerun evidence to the human and never writes this file) |
| `commit.txt` | always, after acceptance | The full accepted commit hash on one line, plain ASCII or UTF-8 text without a byte-order mark. | human |

## Rules

1. Records are append-only. A correction is a new file (for example a new `repair-NN.md`), never an edit of a human decision. Convention and human review enforce two rules here, not hooks: records are append-only, and the orchestrator never rewrites or removes content already recorded in `agent-report.md`, `review-report.md`, or `test-report.md`.
2. Every command result recorded is deterministic output that was actually observed. Commands that were skipped or could not run are recorded as skipped, with the reason.
3. Hidden model reasoning is not stored. Records contain work orders, final reports, deterministic command output, review findings, and human decisions only. Chain-of-thought is neither required nor accepted as evidence.
4. No secrets: no credentials, tokens, account secrets, or `.env` contents appear in any record. Refer to secrets by environment-variable name only.
5. A phase is complete only when `human-gate.md` records ACCEPTED and `commit.txt` records the accepted commit.
