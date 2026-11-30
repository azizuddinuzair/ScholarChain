# Phase 16 work order: evaluate data quality, retrieval, answers, and the agentic factory

Human architect: Uzair Azizuddin. Date: 2026-11-29. Source: docs/course-spec.md, "Phase 16". LIGHTWEIGHT.
Cost: offline. Paid calls allowed ONLY in requirement 4c (Anthropic hard cap $0.50 and 40 calls; Voyage query
embeddings within the free allowance). No AWS calls (the account is torn down and the key deleted).

## Orchestrator procedure
1. Steps 1-4 in order, each delegated in the foreground with this whole work order pasted. Unattended; checkpoints
   waived. BLOCKED-ON: route to the owner; owner human: record it in the report and continue with the remaining
   requirements of the step (do not stop the whole phase for one group).
2. Write docs/agent-runs/phase-16/agent-report.md (step reports verbatim) and review-report.md with the Write tool,
   in every case. Then continue with docs/agent-runs/phase-17/prompt.md in the same way.
3. Long commands: nohup + log under target/, bounded waits, free -h; stop heavy work if available + swap < 1 GiB.
   One heavy JVM at a time (WSL has 8 GB; each local service needs about 1.5 GiB). Never sbt clean, never kill.
4. Allow-listed command forms only (now including python3 experiments/..., python3 evaluation/...,
   python3 -m unittest). If a needed command is not allowed, record it and skip that item.
Safety: never read credential locations, Terraform state or *.tfvars; no recursive search under infra/ or target/
(name exact paths); never print keys.
Report rules: full repository-relative paths; target/ outputs in BUILD OUTPUTS; only commands that ran.

## Rules (course spec)
Freeze raw outputs before writing conclusions (evaluation/raw/<group>/, never edited after collection). Every number
in a summary points to its raw file. Negative results stay. Separate measured facts from interpretation. State
threats to validity and missing data. Benchmark questions and labels are versioned; evaluation data is not generated
by the prompt under evaluation.

## Inputs (exact)
Gold labels evaluation/entity-resolution/gold-labels.csv (human-owned; read only by test code); ER run
target/er-decisions/run=21ef5c6d...; local Hadoop run target/scholarchain-local/snapshot=dblp-2026-11-01/run=7288987e...;
load files target/load-v2/run=e45b5aee...; vector subset target/vector-subset/run=e45b5aee...; benchmark
modules/rag/src/test/resources/benchmark/benchmark-v1-requests.json; Phase 9 live-5 results (see
docs/agent-runs/phase-09/); window records docs/agent-runs/phase-14/human-gate.md (windows 1 and 2) and
docs/agent-runs/phase-15/human-gate.md; evidence manifests evidence/; smoke and demo logs target/window2/ and
target/smoke/ (name exact files from the gate records). Read full paths from manifests; never guess.

## Step 1: entity-resolution-engineer (group 1, evaluation/entity-resolution/**)
Precision, recall, F1, confusion matrix, coverage, unresolved rate, metrics by matching path, from the gold set and the
ER run above (reuse the existing gold-set harness and outputs if they already compute these; rerun only if cheap).
Short error analysis (top error classes with 3 examples each, IDs only). Done when raw + summary files exist.

## Step 2: experiment-engineer (groups 2-6, evaluation/** and experiments/**)
2. Graph correctness on the load-v2 files: referential integrity, duplicate rate, orphan rate, coauthor-edge support
   rate (edges backed by a shared work), the known small-graph test results (cite the Spark test suites that assert
   degree, components, paths, communities, bridges, k-core), and a sampled provenance audit (20 random edges traced
   to their works). Stream the CSVs; bounded memory.
3. Retrieval: recall@K, MRR (and precision@K / nDCG only if labels support them) for graph-only, vector-only and fused
   retrieval on the benchmark questions that have relevance labels, in local mode, no synthesis. If labels are
   missing for a mode, say so; never invent labels.
4. Answers: (a) Phase 9 live-5 baseline numbers; (b) window-2 live results (d01, p01, t01, x01, a01, j01) with claim
   support, abstention correctness and the t01 partially-supported label; (c) OPTIONAL if memory and time allow: one
   local benchmark-v1 run on synthesis-v4 within the cap above, recording claim support rate, identifier and numerical
   accuracy, contradiction rate, abstention quality. Skip (c) rather than risk memory.
5. Performance and cost: EMR Hadoop 10k and 50k step times, Spark on EMR, Neptune load times (both windows), query
   latencies (window 2), elasticity and failure recovery (window 1), costs per provider (AWS about $3 window 1 per
   Billing, window 2 estimate about $3; Anthropic $0.32 at 2026-11-28; Voyage $0).
6. Factory: from docs/agent-runs/** compute first-pass acceptance by agent, BLOCKED-ON events, ownership violations
   caught, reviewer findings by severity, repair iterations per phase, manual interventions, hooks that blocked an
   unsafe action, artifacts needing human rewrite. Script it (experiments/tools/) so it is reproducible.
7. Reproducibility: list what is verified (sbt check passes, deploy from an approved plan twice) and what is pending
   (fresh-clone verification is done by the human on 2026-11-30).
Done when every group has frozen raw files, a summary table and its reproducing command.

## Step 3: documentation-engineer
docs/evaluation.md: one section per group, every number linked to its raw file, facts separate from interpretation,
threats to validity, missing data. No new measurements.

## Step 4: code-reviewer (one round)
Check: numbers match raw files; no invented labels or results; failed and negative results kept; scripts reproduce
the tables; no secret or account ID in outputs. APPROVE or REQUEST_CHANGES.
