# ScholarChain evaluation (Phase 16)

Date: 2026-11-29 (the Phase 16 collection runs carry UTC stamps of 2026-11-30 in their manifests). Owner: `documentation-engineer`.
Source of every number: the frozen raw files and derived tables named next to it. This document adds no
measurement. It copies values from the files below and does not recompute them. Where a value is
interpretation, it is marked as such.

Reading guide:

- "Measured" paragraphs and tables state facts and cite a file.
- "Interpretation" paragraphs are the reading of those facts. They are not measurements.
- "Threats and missing data" paragraphs state what the numbers cannot show.
- Raw files are frozen after collection (`evaluation/raw/<group>/`, and for group 1
  `evaluation/entity-resolution/raw/group-1/`). Tables under `evaluation/results/phase-16/` are derived from them.
- The AWS account is torn down and the access key is deleted. No AWS call was made in Phase 16. The group 4c
  run made 32 Anthropic calls and Voyage query embeddings from a local setup (group 4 below). No
  figure here was re-measured on AWS. (Corrected in Phase 17 after Phase 16 review finding m3.)

Manifests for all groups: `experiments/phase16-evaluation-v1.json` (groups 2 to 7, with the command that
rebuilds each table) and `experiments/phase16-benchmark-live-v1.json` (the group 4c run, written before
the paid run). Group 1: `evaluation/entity-resolution/raw/group-1/manifest.json`.

Group 1 sits under `evaluation/entity-resolution/` because that path has a different owner than
`evaluation/**`.

## Group 1. Entity-resolution data quality

Files: summary `evaluation/entity-resolution/results/phase-16-group-1-summary.md`; raw
`evaluation/entity-resolution/raw/group-1/er-error-analysis.json` and
`evaluation/entity-resolution/raw/group-1/manifest.json`; reported metrics
`evaluation/entity-resolution/results/phase-05-metrics-test.json` and
`evaluation/entity-resolution/results/phase-05-metrics-dev.json`.

### Measured

The test split (100 pairs: 45 MATCH, 30 NON_MATCH, 25 UNSURE) was used once, on 2026-11-16. Phase 16 reran the
harness offline, with no network and no LLM call. It reproduced both splits' metrics exactly
(`er-error-analysis.json`, `reportedMetrics.recomputedEqual`). No parameter was changed.

Test split, from `phase-05-metrics-test.json` (rows copied from the group 1 summary, section 1.1):

| View | tp/fp/fn/tn | Precision | Recall (decided) | F1 | End-to-end recall | Coverage | Unresolved (of 100) |
|---|---|---|---|---|---|---|---|
| before LLM | 20/0/12/20 | 1.000 | 0.625 | 0.769 | 0.444 | 0.693 | 36 |
| after LLM | 20/0/21/20 | 1.000 | 0.488 | 0.656 | 0.444 | 0.813 | 27 |

By match path, test split, after LLM (`phase-05-metrics-test.json`, `afterLlm.path=*`):

| Path | tp/fp/fn/tn | Precision | Recall | Coverage |
|---|---|---|---|---|
| EXACT_ID | 7/0/4/3 | 1.000 | 0.636 | 1.000 |
| DETERMINISTIC_BIBLIOGRAPHIC | 0/0/0/3 | n/a | n/a | 1.000 |
| PROBABILISTIC | 13/0/8/14 | 1.000 | 0.619 | 0.729 |
| LLM_ADJUDICATED | 0/0/9/0 | n/a | 0.000 | 0.900 |

Confusion matrix, test split, after LLM. Rows are labels, columns are ACCEPTED / REJECTED / CONFLICT /
UNRESOLVED: MATCH 20/13/8/4, NON_MATCH 0/17/3/10, UNSURE 0/5/7/13.

Run-level counts over all candidate pairs of the ER run (no labels, before any LLM call), from
`er-error-analysis.json`, `runLevel`:

| Entity kind | Pairs | UNRESOLVED | Unresolved rate |
|---|---|---|---|
| RESEARCHER | 4,986,791 | 861,052 | 0.1727 |
| WORK | 1,210 | 42 | 0.0347 |
| all | 4,988,001 | 861,094 | 0.1726 |

Error analysis, dev and test pooled, after LLM (`er-error-analysis.json`, `errorClasses`). It found 32 errors
and 0 false accepts. Example IDs (up to 3 per class) are in the raw file.

| Error class | Count |
|---|---|
| MATCH_REJECTED_BY_LLM | 16 |
| MATCH_CONFLICT_ID:DBLP_RECORD | 6 |
| MATCH_CONFLICT_ID:DOI | 4 |
| MATCH_REJECTED_PROBABILISTIC | 3 |
| MATCH_REJECTED_PROBABILISTIC:NAME_ONLY | 2 |
| MATCH_CONFLICT_ID:ORCID | 1 |

There are also 41 coverage gaps (decisive labels left UNRESOLVED); the classes are in
`evaluation/entity-resolution/results/phase-16-group-1-summary.md`, section 1.5.

### Interpretation

- Precision is 1.000 on every path and split, so all recall loss comes from rejected, conflicting or unresolved
  matches.
- LLM adjudication raised coverage (0.693 to 0.813) and lowered decided recall (0.625 to 0.488). Its largest effect
  is a negative result: it rejected 16 labelled matches. The group 1 summary concludes its REJECT decisions
  should not be applied in production. Phase 5 reached the same conclusion.
- Some identifier-conflict errors on work pairs may be label errors (Part I / Part II records were found in dev in Phase 5).
  This was not verified for the test split.

### Threats and missing data

- One annotator, one fast pass. 41 of 200 labels are UNSURE (34 of 86 work pairs), so work-pair metrics rest on 22 decisive test labels.
- The gold pairs are a stratified sample. All rates are unweighted sample statistics, and one pair moves a rate by several points.
- The error analysis uses the test split after its single reported use. It is descriptive and tunes nothing.
- All 23 LLM-eligible gold pairs are researcher pairs, so LLM quality on work pairs is unmeasured. One model (`qwen2.5:3b`), one prompt, temperature 0.
- Run-level counts are from a bounded local run, not the full DBLP dump or the EMR runs.
- Thresholds are PROVISIONAL and were never tuned; there is no tuning record.
- Step 1 reported two ad hoc read-only python one-liners over committed metrics files outside test code (one file holds gold-derived per-pair examples). The Step 4 reviewer should judge that against the gold-label rule.

Reproduce: the `GoldEvaluation --mode errors` command in the group 1 summary, section 4 (replay status below).

## Group 2. Graph correctness

Files: raw `evaluation/raw/group-2/run-2/graph-checks.json`, `evaluation/raw/group-2/run-2/provenance-sample.json`,
`evaluation/raw/group-2/graph-checks.json`, `evaluation/raw/group-2/provenance-sample.json`,
`evaluation/raw/group-2/spark-known-graph-tests.json`; tables `evaluation/results/phase-16/group-2-graph-correctness.csv`
(run 2) and `evaluation/results/phase-16/group-2-graph-correctness-run-1.csv`. Input: the load-v2 files for graph run
`e45b5aee...` (19 files). The CSVs were streamed, with about 1 GB peak memory.

### Measured

All values are in `evaluation/results/phase-16/group-2-graph-correctness.csv`.

| Check | Count | Denominator | Rate |
|---|---|---|---|
| Load files matching manifest row count and SHA-256 | 19 | 19 | 1.000000 |
| Node rows with a duplicate ID | 0 | 639,637 | 0 |
| Relationship rows with a duplicate ID | 0 | 1,961,975 | 0 |
| Relationship endpoints missing | 0 | 3,923,950 | 0 |
| Endpoints with the wrong node label | 0 | 3,923,950 | 0 |
| COAUTHORED_WITH duplicate pairs in the same window, and self-loops | 0 and 0 | 1,111,186 | 0 |
| AUTHORED rows duplicating a researcher-work pair | 41 | 378,768 | 0.000108 |
| Coauthor edges backed by a shared work in the window | 1,111,186 | 1,111,186 | 1.000000 |
| Edges with matching joint count, first/last year, representative works | 1,111,186 each | 1,111,186 | 1.000000 |
| Researcher nodes without AUTHORED | 0 | 163,717 | 0 |
| Researcher nodes without COAUTHORED_WITH | 8,150 | 163,717 | 0.049781 |
| Work nodes without AUTHORED | 11,695 | 123,460 | 0.094727 |
| Metrics rows whose coauthor count equals edge degree | 352,293 | 352,293 | 1.000000 |
| Metrics rows whose weighted degree equals the edge weight sum | 352,293 | 352,293 | 1.000000 |
| AUTHORED rows whose mention has an EntityLinkCache item | 28,765 | 378,768 | 0.075944 |
| Cache items agreeing with their AUTHORED row | 28,765 | 28,765 | 1.000000 |
| Sampled coauthor edges traced to their works (rule traced-v2) | 20 | 20 | 1.000000 |

Known small-graph tests: `evaluation/raw/group-2/spark-known-graph-tests.json` lists the Spark test cases that assert
degree, components, paths, communities, bridges and k-core, taken from the `sbt check` log
`target/phase16-er-sbt-check.log`. A test is classed as a "bridges" test when its name contains keywords such as "bridge" or "cross-community" (the rule is stated in the raw file, lines 78-84; Phase 16 review question Q2).
Every suite there shows 0 failed (for example AlgorithmsSuite 9 total,
CoauthorBreadthSuite 8, CommunitySuite 7, ComponentsSuite 7, FactFilesSuite 15; see the file for all suites).

Negative result kept: the first provenance run (rule traced-v1) scored 0 of 20
(`evaluation/results/phase-16/group-2-graph-correctness-run-1.csv`, `evaluation/raw/group-2/provenance-sample.json`).
Its rule wrongly required an EntityLinkCache item for every author mention, but the cache covers 7.6 percent of mentions. Run 2
(traced-v2) fixed the rule and scored 20 of 20. Every other section is identical between the two runs, and both runs are kept.

### Interpretation

- The load files are internally consistent: no duplicate IDs, no dangling references, and every coauthor edge has
  support.
- Three findings are reported but not judged: 41 duplicate author-work pairs, 11,695 works (9.5 percent) without an AUTHORED edge,
  and 8,150 researchers without a coauthor edge (solo authors are expected for part of these).
- A rule bug, not a data defect, caused the 0 of 20 first run. The 20 of 20 result tests a rule written after seeing the
  failure, which weakens it as independent evidence.

### Threats and missing data

- The checks compare the load files with themselves and with rules derived from the same pipeline. They show internal consistency, not agreement with the real world.
- The provenance sample is 20 edges (seed 16). It is small.
- The local Hadoop run was not read, because its outputs are Snappy-compressed and no standard-library reader exists. Provenance stops at
  Work nodes with DBLP keys or DOIs.
- Neptune contents were not queried (the account is torn down). The checks cover the files that were loaded.

Reproduce: the `collect` and `derive` commands in `experiments/phase16-evaluation-v1.json`, group `2-graph-correctness`.

## Group 3. Retrieval

Files: raw `evaluation/raw/group-3/p16-g3-graph-only-2/`, `evaluation/raw/group-3/p09-step5-benchmark/`,
`evaluation/raw/group-3/p09-step5-known-answer/`; tables `evaluation/results/phase-16/group-3-retrieval-summary.csv`,
`group-3-graph-only-p16.csv`, `group-3-graph-p09-step5.csv`, `group-3-vector-only-p09.csv`, `group-3-fused-p09.csv`.
Labels: only the committed benchmark facts (`modules/rag/src/test/resources/benchmark/benchmark-v1.json`) and the known-answer queries
(`modules/rag/src/test/resources/smoke/known-answer-queries-v1.json`). No label was added.

### Measured

From `evaluation/results/phase-16/group-3-retrieval-summary.csv`:

| Mode | Run | Questions scored | Recall@K | MRR | Other |
|---|---|---|---|---|---|
| graph-only | p16-g3-graph-only-2 (current code, no paid call) | 16 ranked lists | 1.000000 | 1.000000 | exact order 16/16; target hits 13/13; institution set 1/1; abstention 6/6 |
| graph-only | p09-step5-benchmark (Phase 9) | 16 ranked lists | 1.000000 | 1.000000 | identical counts to the row above |
| vector-only | p09-step5-known-answer (Phase 9) | 10 single-label | 1.000000 | 1.000000 | hits 10/10; 2 questions not evaluable |
| fused (topic questions) | p09-step5-benchmark (Phase 9) | 2 | 0.000000 | 0.000000 | hits 0 of the relevant authors in the top 5 |

Per-question rows are in the per-question CSV files above. The fused result is a negative result and is kept. In both fused
questions the relevant authors were not among the top 5 candidates (`group-3-fused-p09.csv`, `hits_at_k` 0).

### Interpretation

- The graph query paths return the labelled answers in the labelled order. The labels come from the same load CSVs as the data
  (`expected_facts.py`), so a score of 1.0 shows the query paths are correct, not that the data is.
- The vector-only score is a check that the index works. Phase 9 itself described it this way; it does not measure retrieval quality
  on hard questions. It is 10 items.
- The fused result of 0.0 on two questions says that the combined path did not surface the labelled authors on those two. Two questions do not support a
  claim about fused retrieval in general.

### Threats and missing data

- Vector-only and fused scores come from frozen Phase 9 runs (Phase 9 code, before the Phase 14 retrieval repair), because new Voyage calls
  were allowed only in the group 4c run. Graph scores come from current code.
- precision@K equals recall@K here, because K is the number of labelled items. nDCG was not computed, because the labels have no relevance grades.
- "Fused" has no separate mode in the code. It is defined here as the topic questions, where vector candidates are joined to graph metrics.
- Two institution labels in the known-answer set cannot be scored.

Reproduce: the `run` and table commands under group `3-retrieval` in `experiments/phase16-evaluation-v1.json`.

## Group 4. Answers

Files: raw `evaluation/raw/group-4/p09-step7-live-5/`, `evaluation/raw/group-4/window2/`, `evaluation/raw/group-4/p16-g4c-live-1/`; tables
`evaluation/results/phase-16/group-4-answer-summary-all-runs.csv`, `group-4-claims-*.csv`, `group-4-questions-*.csv`.
Every claim value was checked against the load files and the benchmark facts, never against the prompt under evaluation.

### Measured

From `evaluation/results/phase-16/group-4-answer-summary-all-runs.csv`:

| Run | Questions | Claims verified / labelled / removed | Claim support rate | Identifier accuracy (shown claims) | Number accuracy (shown claims) | Contradictions | Abstention accuracy |
|---|---|---|---|---|---|---|---|
| (a) Phase 9 live-5 | 36 | 95/5/18 | 95/118 = 0.805 | 152/152 | 183/183 | 0/100 | 35/36 = 0.972 |
| (b) Window 2 live (d01, p01, t01, x01, a01, j01) | 6 | 13/1/2 | 13/16 = 0.8125 | 24/24 | 13/13 | 0/14 | 5/6 = 0.833 |
| (c) New local run p16-g4c-live-1 | 36 | 83/6/24 | 83/113 = 0.735 | 140/140 | 142/142 | 0/89 | 34/36 = 0.944 |

Abstention outcomes: live-5 answered 29, correct abstentions 6, false abstentions 1; window 2 answered 4, correct 1, false 1; 4c answered 28, correct 6,
false 2 (`group-4-questions-*.csv`).

Removed claims whose structured values are consistent with the ground truth: live-5 17 of 18, window 2 2 of 2, 4c 21 of 24 (same summary file).

Window 2 per question (`group-4-questions-window2.csv`, `group-4-claims-window2.csv`):

- d01: answered, 8 verified claims.
- p01: answered, 3 verified, 1 removed.
- t01: answered, 0 verified, 1 labelled PARTIALLY_SUPPORTED, 1 removed. The labelled claim (team of 8) matches the ground truth in its structured values.
  The removed claim also has correct values.
- x01: answered, 2 verified, no forbidden term shown.
- a01: abstained with reason AMBIGUOUS_NAME, a correct abstention.
- j01: abstained with INVALID_LLM_OUTPUT, counted as a false abstention against the label. The request was sent as a plain question, not the structured
  benchmark request (Step 2 report, assumption 4).

Spend of run (c): USD 0.0955502 over 32 Anthropic calls (cap USD 0.50 and 40 calls), plus 18 Voyage tokens at USD 0
(`evaluation/results/phase-16/group-5-llm-cost.csv`, `evaluation/raw/group-5/llm-ledgers/p16-g4c-live-1.jsonl`).

### Interpretation

- No shown claim contradicted the ground truth in any run, and every shown identifier and number was correct. The checker only sees structured values.
- Claim support fell from 0.805 (live-5) to 0.735 (4c), and removed claims rose from 18 to 24. Both runs record synthesis prompt `synthesis-v4` and model `claude-haiku-5-5`
  (`group-4-questions-p09-live-5.csv`, `group-4-questions-p16-live-1.csv`), but they are one sample each and ran at different code revisions, so this is a difference, not a measured trend. No cause was measured.
- Most removed claims have correct structured values (17/18, 2/2, 21/24). The verifier removes them for other reasons (for example
  `UNCOVERED_ID`, `UNCOVERED_ORDINAL`, `INTERPRETIVE_TEXT_UNCHECKED` in `group-4-claims-window2.csv`), so the verifier is conservative. This is not a measure of verifier accuracy.

### Threats and missing data

- Single runs, no repetition, and LLM output is not deterministic. A rate moves several points with one claim.
- The independent check covers identifiers and numbers, not wording, so a correct-value claim with wrong wording would pass.
- Window-2 answers cover six questions, not all 36. Window-2 x01, a01 and j01 latencies were not recorded (group 5).
- Window-2 service ledgers were deleted at cleanup, so window-2 LLM spend is an estimate only.
- Run (c) used Voyage query embeddings and Anthropic calls on a local setup, not the deployed AWS services.

Reproduce: the `score` and `summary` commands under group `4-answers` in `experiments/phase16-evaluation-v1.json`; the 4c run is described in `experiments/phase16-benchmark-live-v1.json`.

## Group 5. Performance and cost

Files: raw `evaluation/raw/group-5/pipeline/`, `elasticity-v1/`, `failure-recovery-v1/`, `neptune-load/`, `llm-ledgers/`, `llm-ledgers-service-local/`,
`cost-sources.json`; window-2 latencies from `evaluation/raw/group-4/window2/*-results.tsv`.

### Measured

EMR steps, from `evaluation/results/phase-16/group-5-emr-crosscheck.csv` (1 primary + 1 core, `m5.xlarge`, on-demand):

| Run | Works | Half | Result | Provisioning (s) | Step (s) | Cluster lifetime (s) |
|---|---|---|---|---|---|---|
| w10000-886cd5d91ecf-20261126T020314Z | 10,000 | Hadoop | COMPLETED | 257.6 | 884.2 | 1,221.8 |
| w50000-5fe51146a5a5-20261126T053943Z | 50,000 | Hadoop | COMPLETED | 255.4 | 1,070.2 | 1,405.3 |
| w10000-886cd5d91ecf-20261126T023051Z | 10,000 | Spark | FAILED | 286.3 | 54.4 | 375.4 |
| w10000-8ccb93e24808-20261126T030154Z | 10,000 | Spark | COMPLETED | 254.7 | 1,300.4 | 1,648.9 |

Three Hadoop 10k attempts never started a cluster (`NOT_STARTED`: `w10000-164188459d2d-...`, `w10000-498b62950668-...`, `w10000-886cd5d91ecf-20261126T015547Z`).
Per-run timing tables: `evaluation/results/phase-16/group-5-emr-<commit>/timings.csv`.

Neptune load, from `evaluation/results/phase-16/group-5-neptune-load.csv`:

- Window 1: loader runs on 2026-11-26T00:56:48Z, 02:03:03Z and 03:15:26Z were cancelled or failed (LOAD_CANCELLED_DUE_TO_ERRORS; the edge loads then failed on
  unsatisfied dependency). The 2026-11-26T00:20:15Z record has no status and no counts. The successful load of the load-v2 files started at 05:39:38Z: nodes 10,661,816 records in 416 s, edges 10,496,456 in 1,286 s, 0 errors.
- Window 2 (start 2026-11-29T23:24:18Z): nodes 1,169 s, edges 1,299 s, status LOAD_COMPLETED, 0 errors.

Window-2 query latencies, from `evaluation/results/phase-16/group-5-window2-latency.csv` (milliseconds):

| Request | d01 | p01 | t01 |
|---|---|---|---|
| graph-probe | 5,488 | 4,452 | 4,862 |
| query (POST /v1/query) | 27,093 (HTTP 202, async) | 15,635 | 11,312 |

Two earlier attempts (`attempt-1`, `attempt-2`) returned HTTP 500 on the query after 16,732 ms and 23,917 ms. They are kept in the same file.

Elasticity (window 1), `evaluation/raw/group-5/elasticity-v1/derived-scaling-metrics.csv` and `derived-load-summary.csv`: the scale-out target was 4 tasks and the
observed maximum was 3. Scale-in to 1 was reached 1,137.229 s after the load stopped. Load steps (concurrency 2, 4, 8, 16, 16): p95 1,089.885, 1,631.221, 2,728.057,
4,489.874, 4,409.540 ms; 4,386 requests, 4,383 2xx, 3 HTTP 429, 0 5xx.

Failure recovery (window 1), `evaluation/results/phase-16/group-5-failure-recovery.csv`: 355 requests, 351 after the stop. 16 were not 2xx
(2 x 502 and 14 x 503), all within 63.125 s after the stop. The first 2xx after the last error came at 65.680 s. The largest latency after the stop was 3,368.232 ms.
CloudWatch shows a running count of 0 in minute 07:07 and 2 target 5xx in minute 07:08.

LLM cost, from `evaluation/results/phase-16/group-5-llm-cost.csv` (recomputed from ledgers): live-3 USD 0.1156094, live-4 USD 0.0858063, live-5 USD 0.1018457
(sum USD 0.3032614, equal to the human record); Phase 10 local service USD 0.0081715; Phase 16 4c USD 0.0955502. Live-3 had 45 MALFORMED_OUTPUT of 55 calls.

Provider costs, transcribed from human records (`evaluation/raw/group-5/cost-sources.json`; nothing here is measured in Phase 16):

| Provider | Value | Status |
|---|---|---|
| AWS window 1 | about USD 3 | Billing console reading, `docs/agent-runs/phase-14/human-gate.md:92` |
| AWS window 2 | about USD 3 | human estimate, not confirmed in Billing, `docs/agent-runs/phase-14/human-gate.md:202` |
| Anthropic | USD 0.32 up to 2026-11-28 | Billing console reading; excludes the 4c run |
| Voyage | USD 0 | free allowance |

### Interpretation

- The Spark job took longer than the Hadoop 10k step (1,300.4 s vs 884.2 s), and the 50k Hadoop step took 1.21 times the 10k step for 5 times the works (1,070.2 / 884.2). One run per configuration,
  so these are observations, not scaling laws.
- Elasticity did not reach its target (3 of 4 tasks). Scale-in took about 19 minutes.
- During failure recovery, clients saw 16 server errors within the first minute. Step 2 notes that the human record does not mention them. This is a negative result.

### Threats and missing data

- AWS costs are quoted, not measured, and window 2 is an estimate. There was no billing access in Phase 16. Charges can lag up to 24 hours.
- The window-1 Neptune record at 00:20:15Z has no counts. EMR cluster and step JSON was never collected in window 1, and the performance-v1 local timings were never run.
- The failure-recovery 5 s poll was not run, so the replacement-task times (+33 s, +67 s) exist only in the human record.
- Window-2 x01, a01 and j01 latencies were not recorded.
- Window 2 service LLM ledgers are gone, so the LLM share is the human estimate of about USD 0.10.
- The frozen window-2 smoke logs contain the destroyed ALB DNS name and S3 bucket names (not secrets).
- The load-test throughput (about 4.9 requests/s) comes from one small deployment and one run. Workstation clocks were corrected onto the AWS clock with an uncertainty of about 143 ms (`derived-scaling-metrics.csv`).

Reproduce: the table commands under group `5-performance-cost` in `experiments/phase16-evaluation-v1.json`.

## Group 6. The agentic factory

Files: raw `evaluation/raw/group-6/factory-metrics.json` and `evaluation/raw/group-6/factory-matches.jsonl` (every match with file and line); tables
`evaluation/results/phase-16/group-6/per-phase.csv`, `first-pass-by-agent.csv`, `blocked-on-by-owner.csv`, `verdicts.csv`. Script: `experiments/tools/factory.py`
(tests: `experiments/tests/test_factory.py`). The method is text rules over `docs/agent-runs/`.

### Measured

- First review round per phase: 9 APPROVE, 6 REQUEST_CHANGES (`per-phase.csv`, TOTAL row). All review verdicts: 30 APPROVE, 17 REQUEST_CHANGES (`verdicts.csv`).
- Repair files: 38. BLOCKED-ON events: 44, of which 15 to `human` as counted by `blocked-on-by-owner.csv`. The Phase 16 review (m1) found that the
  collector counts the owner text unnormalised, so lines 11 and 12 of that file (also blocks on the human) are counted apart and the true number is at least 17.
  The collector was not fixed in Phase 17; treat 15 as a lower bound.
- Reviewer findings: 4 critical, 34 major, 108 minor.
- First-pass completion by agent (`first-pass-by-agent.csv`): `hadoop-engineer` 0 of 3 phases COMPLETE (3 BLOCKED-ON); `dataset-engineer` 1 of 2; `domain-engineer` 7 of 10;
  `build-engineer` 8 of 10; entity-resolution, infra, rag, service, spark, storage and test engineers 100 percent of their reports (3, 4, 5, 2, 5, 5, 5 phases).
- Repair iterations are per phase in `per-phase.csv` (for example phase-01 6, phase-04 4, phase-05 5, phase-09 5, phase-14 6).
- Other line counts (`per-phase.csv` TOTAL row): hook-block lines in gate records 34; stop-hook warning lines 15; manual-intervention lines 27; human-rewrite lines 59;
  incident lines 161; ownership-violation mentions not negated 7.

### Interpretation

- The agent first-pass rate is a count of agent report statuses, not a quality measure. A phase that ends BLOCKED-ON counts against the agent even when the block is correct behavior under the ownership rules.
- The hook-block, rewrite, manual-intervention and incident counts are noisy. They also match design discussion about those topics. Treat them as upper bounds of text mentions, not event counts.
- The review process did find defects: 4 critical and 34 major findings across the project.

### Threats and missing data

- Counts come from prose and rely on fixed phrases. They can over-count and under-count.
- The factory records end at the Phase 16 work, and phase-16 and phase-17 rows are not complete.
- Step 2 records an incident for review: after the first hook block it retried a command with the `evidence/` arguments removed, which arguably counts as splitting the work (the retry was also blocked and wrote nothing).
  It read `evidence/20261126T072326Z/SUMMARY.txt` with the Read tool, the permitted alternative.

Reproduce: `collect` and `derive` under group `6-factory` in `experiments/phase16-evaluation-v1.json`.

## Group 7. Reproducibility

Status: not collected. No raw file and no table exist for group 7 (`evaluation/raw/group-7/` and `evaluation/results/phase-16/group-7-reproducibility.csv` are absent).
The collection command was blocked twice by `.claude/hooks/protect-constitution.sh` (Step 2 report, BLOCKED-ON EVIDENCE). The tool `evaluation/tools/repro_check.py`
exists and is unit-tested, but was not run on real data. The two commands the human must run are in the Step 2 report, MANUAL ACTION REQUIRED.

What is recorded elsewhere, with its source, and is not re-verified here:

- Step 1 `sbt check` passed in this phase (`[success] Total time: 858 s`), log `target/phase16-er-sbt-check.log`.
- Deployments from approved plans: the Step 2 report lists two plans in each AWS window, all with a clean working tree. The sources are the `target/deploy*.log` and `target/window2/*.log` files,
  and the evidence manifests `evidence/20261126T072326Z/SUMMARY.txt` and `evidence/20261130T021338Z/SUMMARY.txt`. They were not collected into a raw file.
- Smoke results from those manifests as reported in Step 2: window 1 9 of 11 PASS, window 2 11 of 14 PASS.
- Done after this document was written: fresh-clone verification, PASS on 2026-11-30 (docs/agent-runs/phase-17/fresh-clone-check.txt).
- Pending: window-2 billing confirmation; EMR cluster and step JSON; performance-v1 local timings; the failure-recovery 5 s poll.

## Command replay status

Replayed for this document: `python3 -m unittest discover -s evaluation` and `python3 -m unittest discover -s experiments` (both pass), and a check that every
repository path named in this file exists (only the two absent group 7 outputs and two `file:line` citations do not resolve as files).
Not replayed: the `GoldEvaluation` sbt command, the `QueryMain` runs, the load-file scans and the `collect` commands, because they need the large local
`target/` run directories, paid calls or heavy JVMs, and no measurement was to be repeated in this step. Their outputs are the frozen files cited above.
