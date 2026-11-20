# Agent report conventions (human-written, 2026-11-20)

Phase records under docs/agent-runs/ are verbatim evidence. They are never rewritten after the fact; corrections
are appended and dated. This note explains how to read the FILES lists in reports up to Phase 8, and the rule used
from Phase 9 on.

## Reading reports from Phases 1-8
- Shortened paths: some reports list paths relative to a module (for example `src/main/scala/...` or
  `scholarchain/spark/...`) instead of from the repository root. The full path is `modules/<module>/` plus the
  listed path; the owning module is the report's OWNER territory.
- Build outputs: paths under `target/` (run outputs, logs, load files, fact files, embedding stores) are
  gitignored by design and never appear in a commit. They are evidence of what ran, not committed files.
- Directory names: entries such as `tests` or `docs` name a directory whose files are listed elsewhere in the
  same report or in the phase commit.
- Cross-phase repairs: a file changed by a repair routed during a later phase is committed with that later phase,
  so it can appear in an earlier phase's report but in a later phase's commit.

## Rule from Phase 9 on
- FILES CREATED and FILES MODIFIED list every changed file with its full repository-relative path.
- Outputs under `target/` go in a separate BUILD OUTPUTS list.
- Gate commits are split per agent territory, each with the message `phase-NN <agent>: <what>`, followed by
  `phase-NN human: ...` commits for the human-owned records.
