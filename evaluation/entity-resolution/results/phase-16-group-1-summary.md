# Phase 16, group 1: entity-resolution data quality

Owner: `entity-resolution-engineer`. Date: 2026-11-29. Offline: no network and no LLM call.

Raw files (frozen):

- `evaluation/entity-resolution/results/phase-05-metrics-test.json`: the reported metrics. They come from
  the single use of the test split on 2026-11-16 (`evaluation/entity-resolution/results/test-split-use.md`).
- `evaluation/entity-resolution/results/phase-05-metrics-dev.json`: dev-split metrics.
- `evaluation/entity-resolution/results/phase-05-adjudication-run.json`: the live LLM run (23 calls).
- `evaluation/entity-resolution/raw/group-1/er-error-analysis.json`: Phase 16 error classes, pooled
  confusion matrices, and run-level counts.
- `evaluation/entity-resolution/raw/group-1/manifest.json`: inputs, versions, SHA-256 hashes, and the command.

The Phase 16 harness run recomputed every before-LLM and after-LLM metric group for both splits. They
equal the Phase 5 files exactly (`er-error-analysis.json`, `reportedMetrics.recomputedEqual`; log
`target/phase16-er-errors.log`). No threshold, weight, prompt, model, or other parameter was chosen
or changed. The gold set stays closed to tuning.

System under evaluation: ER run `sc:run:21ef5c6d…ac099`, policy `er-v1`, rules `er-rules-2`,
features `mf-v2`. Thresholds are PROVISIONAL: accept 0.93, reject 0.35, LLM band [0.65, 0.93],
`llmMinConfidence` 0.7. LLM adjudication used `qwen2.5:3b@357c53fb…`, prompt `adjudicate-v1`.

Conventions (from the raw files):

- The positive class is MATCH. ACCEPTED counts as predicted positive. REJECTED and CONFLICT count as
  predicted negative.
- UNRESOLVED is not a decision and is left out of P and R.
- UNSURE labels are left out of P, R, and F1.
- Coverage = decided MATCH/NON_MATCH pairs ÷ all MATCH/NON_MATCH pairs.
- End-to-end recall counts an UNRESOLVED MATCH as missed.

## 1. Measured facts

### 1.1 Reported metrics: test split (100 pairs: 45 MATCH, 30 NON_MATCH, 25 UNSURE)

Source: `phase-05-metrics-test.json`, keys `beforeLlm` and `afterLlm`.

| View, group | n | tp/fp/fn/tn | P | R | F1 | End-to-end R | Coverage | Unresolved (all labels) |
|---|---|---|---|---|---|---|---|---|
| before LLM, all | 100 | 20/0/12/20 | 1.000 | 0.625 | 0.769 | 0.444 | 0.693 | 36 |
| after LLM, all | 100 | 20/0/21/20 | 1.000 | 0.488 | 0.656 | 0.444 | 0.813 | 27 |
| after, RESEARCHER | 57 | 17/0/13/14 | 1.000 | 0.567 | 0.723 | 0.515 | 0.830 | 10 |
| after, WORK | 43 | 3/0/8/6 | 1.000 | 0.273 | 0.429 | 0.250 | 0.773 | 17 |

Unresolved rate on the test sample: 36/100 before LLM and 27/100 after it.

### 1.2 Metrics by match path (test split)

Source: `phase-05-metrics-test.json`, `beforeLlm.path=*` and `afterLlm.path=*`. The after view uses
the path after LLM adjudication.

| Path | View | n | tp/fp/fn/tn | P | R | F1 | Coverage |
|---|---|---|---|---|---|---|---|
| EXACT_ID | before = after | 19 | 7/0/4/3 | 1.000 | 0.636 | 0.778 | 1.000 |
| DETERMINISTIC_BIBLIOGRAPHIC | before = after | 3 | 0/0/0/3 | n/a | n/a | n/a | 1.000 |
| PROBABILISTIC | before | 78 | 13/0/8/14 | 1.000 | 0.619 | 0.765 | 0.603 |
| PROBABILISTIC | after | 68 | 13/0/8/14 | 1.000 | 0.619 | 0.765 | 0.729 |
| LLM_ADJUDICATED | after | 10 | 0/0/9/0 | n/a | 0.000 | n/a | 0.900 |

For the same table on the dev split, see `phase-05-metrics-dev.json`. Dev after LLM, all pairs: P 1.000, R 0.686, F1
0.814, coverage 0.679. LLM_ADJUDICATED on dev: 1/0/7/0, R 0.125.

### 1.3 Confusion matrices (test split)

Rows are labels. Columns are ACCEPTED / REJECTED / CONFLICT / UNRESOLVED. Source:
`phase-05-metrics-test.json`, `*.all.matrix`.

| Label | Before LLM | After LLM |
|---|---|---|
| MATCH (45) | 20 / 4 / 8 / 13 | 20 / 13 / 8 / 4 |
| NON_MATCH (30) | 0 / 17 / 3 / 10 | 0 / 17 / 3 / 10 |
| UNSURE (25) | 0 / 5 / 7 / 13 | 0 / 5 / 7 / 13 |

### 1.4 Run-level coverage and unresolved rate (all candidate pairs, no labels)

Source: `er-error-analysis.json`, `runLevel` (from the ER run's `counts.json`). These counts are
before LLM adjudication, because the ER run made no LLM calls.

| Entity kind | Pairs | ACCEPTED | REJECTED | CONFLICT | UNRESOLVED | Unresolved rate |
|---|---|---|---|---|---|---|
| RESEARCHER | 4,986,791 | 1,036,493 | 2,987,934 | 101,312 | 861,052 | 0.1727 |
| WORK | 1,210 | 24 | 75 | 1,069 | 42 | 0.0347 |
| all | 4,988,001 | | | | 861,094 | 0.1726 |

By path, only PROBABILISTIC leaves pairs unresolved: researcher 861,052 of 4,281,194 (0.2011), work
42 of 130 (0.3231). EXACT_ID and DETERMINISTIC_BIBLIOGRAPHIC unresolved: 0. LLM-eligible researcher
pairs: 819,990. LLM-eligible work pairs: 0.

### 1.5 Error analysis (dev and test pooled, 159 decisive labels, after LLM)

Source: `er-error-analysis.json`, `errorClasses` and `coverageGapClasses`. Class rules are in
`modules/entity-resolution-llm/src/test/scala/scholarchain/entityresolutionllm/evaluation/ErrorAnalysis.scala`.
Each class lists up to 3 example IDs in ID order.

- False accepts (NON_MATCH ACCEPTED): **0**.
- Errors: 32, equal to fn 11 (dev) + 21 (test).
- Coverage gaps: 41 (decisive labels left UNRESOLVED).

| Error class | Count (dev/test) | Examples |
|---|---|---|
| MATCH_REJECTED_BY_LLM | 16 (7/9) | `er-pair:0dc1df92…`, `er-pair:2f2b5916…`, `er-pair:4bdd5728…` |
| MATCH_CONFLICT_ID:DBLP_RECORD | 6 (2/4) | `er-pair:1dd3222c…`, `er-pair:3529a207…`, `er-pair:39b5f6a4…` |
| MATCH_CONFLICT_ID:DOI | 4 (0/4) | `er-pair:58c23b89…`, `er-pair:73f4b174…`, `er-pair:908a988e…` |
| MATCH_REJECTED_PROBABILISTIC (score below reject) | 3 (0/3) | `er-pair:029fe81d…`, `er-pair:0c95b670…`, `er-pair:0e4b58d1…` |
| MATCH_REJECTED_PROBABILISTIC:NAME_ONLY | 2 (1/1) | `er-pair:3440eb88…`, `er-pair:89427ef4…` |
| MATCH_CONFLICT_ID:ORCID | 1 (1/0) | `er-pair:e7f0f01e…` |

| Coverage-gap class | Count (dev/test) | Examples |
|---|---|---|
| NON_MATCH_UNRESOLVED:OUTSIDE_LLM_BAND | 14 (9/5) | `er-pair:26ffacf3…`, `er-pair:522f8f3c…`, `er-pair:54faa4d1…` |
| NON_MATCH_UNRESOLVED:ID_DISAGREEMENT_BLOCKS_MERGE | 13 (9/4) | `er-pair:0e2bbc76…`, `er-pair:162e698d…`, `er-pair:1f1d4438…` |
| MATCH_UNRESOLVED:OUTSIDE_LLM_BAND | 5 (2/3) | `er-pair:10427d26…`, `er-pair:5cb9089f…`, `er-pair:6eafdd3b…` |
| MATCH_UNRESOLVED:ID_DISAGREEMENT_BLOCKS_MERGE | 3 (2/1) | `er-pair:30fe18f1…`, `er-pair:9c584ae0…`, `er-pair:b217cc5b…` |
| MATCH_UNRESOLVED:LLM_ABSTAIN | 3 (3/0) | `er-pair:6b45ba3b…`, `er-pair:ba35841d…`, `er-pair:f4d2a02a…` |
| MATCH_UNRESOLVED:LLM_INVALID | 2 (2/0) | `er-pair:ae4acd09…`, `er-pair:f2e6f10e…` |
| NON_MATCH_UNRESOLVED:LLM_ABSTAIN | 1 (0/1) | `er-pair:894ff5da…` |

Full 64-hex IDs are in the raw JSON.

Pooled confusion matrix, after LLM (descriptive only; `pooledDevAndTest.afterLlm`):

- MATCH 89: 44 / 21 / 11 / 13.
- NON_MATCH 70: 0 / 31 / 11 / 28.
- UNSURE 41: 2 / 7 / 12 / 20.
- P 1.000, R 0.579, F1 0.733, coverage 0.742.

## 2. Interpretation

1. **Precision is 1.000 on every path and split.** No NON_MATCH was accepted. All recall loss comes
   from MATCH pairs that were REJECTED or put in CONFLICT, and from pairs left UNRESOLVED.
2. **The largest error class is the LLM rejecting labelled matches** (16 of 32 errors). On the test
   split, LLM adjudication raised coverage from 0.693 to 0.813, but it lowered decided recall from
   0.625 to 0.488 and left end-to-end recall unchanged at 0.444. The model's REJECT decisions should
   not be applied in production. Phase 5 reached the same conclusion (`phase-05-evaluation.md`
   section 5). Changing the prompt or model would make a new version, and evaluating it needs new
   labels.
3. **Identifier conflicts on work pairs are the second-largest class** (DBLP_RECORD 6 and DOI 4, all
   work pairs). Phase 5 found that some dev examples of this kind are Part I / Part II records,
   where the conflict may be correct and the label doubtful. In this data, a CONFLICT may therefore
   be a label error rather than a system error. This is not verified for the test examples.
4. **Most coverage gaps are NON_MATCH pairs** (28 of 41). The system withholds these pairs instead
   of rejecting them: either the score is outside the LLM band but above reject, or an identifier
   disagreement blocks a merge. Leaving them unresolved costs coverage, not precision.
5. **Run level**: about 17 % of all candidate pairs stay UNRESOLVED, all of them on the
   PROBABILISTIC path. The per-run LLM cap (300) cannot cover the 819,990 eligible researcher pairs.

## 3. Threats to validity and missing data

- The labels come from a single annotator in a fast pass. 41 of 200 are UNSURE (34 of 86 work
  pairs), so the work-pair metrics rest on 22 decisive test labels.
- The gold pairs are a stratified sample with unequal inclusion probabilities. All rates are
  unweighted sample statistics, not population estimates. With 100 pairs per split, a single pair
  moves a rate by several points.
- The error analysis pools dev and test after the test split's single reported use. It is
  descriptive only and drives no parameter. Phase 5 did not mine the test split for errors, and this
  analysis does (IDs and classes only).
- LLM outcomes are cached responses from one model, one prompt, and temperature 0. Only 23 gold
  pairs were LLM-eligible, and all of them were researcher pairs. No work pair reaches the LLM, so
  LLM quality on work pairs is unmeasured.
- The run-level counts cover a bounded local run (DBLP prefix plus enrichment samples). They are not
  measured on the full DBLP dump or on the EMR runs.
- Thresholds are PROVISIONAL and were never tuned. There is no tuning record.

## 4. Reproduce

Run from the repository root, one sbt command at a time. No network is used.

```text
sbt -batch "entityResolutionLlm/Test/runMain scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root <repo> --mode errors --examples 3"
```

The command writes `target/phase-16-eval/er-error-analysis.json`, which is byte-identical to the
raw copy, and `target/phase-16-eval/er-classified-examples.csv` (SHA-256 in `manifest.json`). It
fails if the recomputed metrics differ from the Phase 5 files. Requirements: the ER run under
`target/er-decisions/` and the pipeline run under `target/scholarchain-local/` named in
`manifest.json`.
