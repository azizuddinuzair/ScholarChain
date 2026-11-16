# Phase 5 Session C: entity-resolution evaluation (lightweight mode)

Owner: `entity-resolution-engineer`. Date: 2026-11-16. One evaluation pass, no threshold or weight
tuning. All thresholds stay PROVISIONAL.

Machine-readable results beside this file:

- `phase-05-metrics-dev.json`: dev split metrics, LLM summary, Q1 check, representative errors.
- `phase-05-metrics-test.json`: test split metrics (the single use of the test split).
- `phase-05-adjudication-run.json`: the live LLM run (call count, timing, per-pair outcomes; no labels).

These three files are byte-identical copies of what the harness wrote to `target/phase-05-eval/`.
The harness recomputes them from the committed labels, split, cache, review-queue files, and the ER
run under `target/er-decisions/`.

## 1. What was evaluated

| Item | Value |
|---|---|
| ER run | `sc:run:21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099` (step 6a run; input run `sc:run:7288987e…c59e8`) |
| Policy, rules | `er-v1`, `er-rules-2`, feature set `mf-v2` |
| Thresholds (PROVISIONAL, unchanged) | accept 0.93, reject 0.35, LLM band [0.65, 0.93], `llmMinConfidence` 0.7 |
| Config | `config/local-placeholders.conf` (includes `config/scholarchain.conf`), loaded with no environment override; entityResolution hash `sha256:f01f0d80b2994778501b95bd344ca5f8181e6f5fad76e72068437321004604d5`, equal to the run manifest's `configHash` |
| Model | Ollama `qwen2.5:3b`, digest `357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b`, `http://127.0.0.1:11434`, temperature 0, seed 441, num_ctx 2048, num_predict 200 |
| Prompt | `adjudicate-v1` (`prompts/entity-resolution/adjudicate-v1.md`) |
| Gold labels | `evaluation/entity-resolution/gold-labels.csv`, 200 rows, frozen in commit `5787e887f502cb22c0c92ff6fe34f6a6df836b29` |
| Split | `evaluation/entity-resolution/splits/phase-05-split.csv`, seed `20261116` |

## 2. Method

Harness: `modules/entity-resolution-llm/src/test/scala/scholarchain/entityresolutionllm/evaluation/`
(`GoldEvaluation`, `GoldSet`, `Metrics`), run through `entityResolutionLlm/Test/runMain`. No code
under any `src/main` reads the gold labels, the split, or the review mapping file.

1. **Label validation (step 1).** Header `candidate_pair_id,label,notes`; 200 data rows; IDs unique,
   well formed, and all in `review-queue.csv`; labels in {match, non_match, unsure}
   (case-insensitive, trimmed). Result: valid. Counts: researcher MATCH 62, NON_MATCH 45, UNSURE 7;
   work MATCH 27, NON_MATCH 25, UNSURE 34.
2. **Prompt consistency (step 2).** The `text` block under "Instruction" in the prompt file equals
   `AdjudicationPrompt.Instruction`, and the `json` block under "Response schema" equals
   `ResponseSchema.Json`. The harness also parsed the adapter's own chat body
   (`OllamaAdapter.chatBody`) for a real request: its system message equals the file's
   instruction, its `format` equals the file's schema, and its user message is the rendered INPUT.
   Result: identical.
3. **Split (step 3).** Within each entity kind, pairs are ordered by SHA-256 hex of
   `"20261116:<candidate_pair_id>"`. The first floor(n/2) pairs are dev and the rest are test.
   Researcher 57/57, work 43/43. The method and seed are recorded in
   `splits/phase-05-split-manifest.json`. Every evaluation run checks the committed split against a
   fresh recomputation.
4. **LLM adjudication (step 4).** The harness selected gold pairs whose system decision is
   PROBABILISTIC, UNRESOLVED, and LLM-eligible: 23 pairs, all researcher mention pairs. No work
   pair in the run is LLM-eligible (run counts: work `llmEligible` 0). The harness re-decided each
   pair's recorded evidence from the run's `match-decision-v4` output with the committed policy,
   and each result equalled the recorded decision.
   - The adjudication input is built from the source records only (J01/J02 work and mention
     records) by `AdjudicationInputs` (new, `src/main`; no label input). The request carries only
     the rendered INPUT: names, coauthors, affiliations, venue names, and years.
   - Calls went through `CachingAdjudicationPort` over `OllamaAdapter`, with cache directory
     `evaluation/entity-resolution/adjudication-cache/`. The cache is keyed by input hash, prompt
     version, model digest, and policy version.
   - Live calls: 23 (cap 150 for the session; this run's adapter budget was 23). Digest checks: 23,
     all serving the pinned digest. Time per live call: mean 2777 ms, min 2316 ms, max 10742 ms
     (the first call includes model load), 63.9 s in total.
   - Outcomes: ACCEPT 1, REJECT 16, ABSTAIN 4, INVALID 2 (one `REASON_DOES_NOT_FIT`, one
     `FOREIGN_IDENTIFIER`; both left the pair UNRESOLVED), unavailable 0.
   - The metrics runs recomputed LLM outcomes from the cache through a port that has no network
     access: 23 cache hits, 0 misses.
5. **Metrics (step 5).** These were computed once per split: dev first, then test once.
   Conventions:
   - Positive class: MATCH. Predicted positive: ACCEPTED. Predicted negative: REJECTED or CONFLICT
     (a conflict never merges).
   - UNRESOLVED is its own column and is not counted as a decision. UNSURE labels are counted but
     left out of precision, recall, and F1.
   - Coverage = decided MATCH/NON_MATCH pairs ÷ all MATCH/NON_MATCH pairs.
   - End-to-end recall counts UNRESOLVED MATCH pairs as missed.
   - "Path after LLM" is `LLM_ADJUDICATED` for every adjudicated pair, including those that
     abstained or answered invalidly (still UNRESOLVED).

## 3. Results

### 3.1 Overall, by entity kind

| Split | View | n | P | R (decided) | F1 | End-to-end R | Coverage | Unresolved (all labels) |
|---|---|---|---|---|---|---|---|---|
| dev | before LLM | 100 | 1.000 | 0.852 | 0.920 | 0.523 | 0.583 | 42 |
| dev | after LLM | 100 | 1.000 | 0.686 | 0.814 | 0.545 | 0.679 | 34 |
| test | before LLM | 100 | 1.000 | 0.625 | 0.769 | 0.444 | 0.693 | 36 |
| test | after LLM | 100 | 1.000 | 0.488 | 0.656 | 0.444 | 0.813 | 27 |

| Split | Kind | View | P | R | F1 | Coverage |
|---|---|---|---|---|---|---|
| dev | RESEARCHER | before | 1.000 | 0.857 | 0.923 | 0.574 |
| dev | RESEARCHER | after | 1.000 | 0.591 | 0.743 | 0.722 |
| dev | WORK | before = after | 1.000 | 0.846 | 0.917 | 0.600 |
| test | RESEARCHER | before | 1.000 | 0.810 | 0.895 | 0.660 |
| test | RESEARCHER | after | 1.000 | 0.567 | 0.723 | 0.830 |
| test | WORK | before = after | 1.000 | 0.273 | 0.429 | 0.773 |

### 3.2 By match path

Each cell gives tp/fp/fn/tn, then P, R, and coverage. "n/a" means the denominator is 0.

| Split | Path | Before LLM | After LLM |
|---|---|---|---|
| dev | EXACT_ID | 14/0/1/8, P 1.000, R 0.933, cov 1.000 | same |
| dev | DETERMINISTIC_BIBLIOGRAPHIC | 0/0/0/4, P n/a, R n/a, cov 1.000 | same |
| dev | PROBABILISTIC | 9/0/3/10, P 1.000, R 0.750, cov 0.386 | 9/0/3/10, P 1.000, R 0.750, cov 0.500 (13 pairs moved to LLM_ADJUDICATED) |
| dev | LLM_ADJUDICATED | — | 1/0/7/0, P 1.000, R 0.125, cov 0.615 |
| test | EXACT_ID | 7/0/4/3, P 1.000, R 0.636, cov 1.000 | same |
| test | DETERMINISTIC_BIBLIOGRAPHIC | 0/0/0/3, P n/a, R n/a, cov 1.000 | same |
| test | PROBABILISTIC | 13/0/8/14, P 1.000, R 0.619, cov 0.603 | 13/0/8/14, P 1.000, R 0.619, cov 0.729 (10 pairs moved) |
| test | LLM_ADJUDICATED | — | 0/0/9/0, P n/a, R 0.000, cov 0.900 |

The JSON files also break each path down by entity kind.

### 3.3 Confusion matrices

Rows are labels. Columns are system outcomes in the order ACCEPTED / REJECTED / CONFLICT /
UNRESOLVED.

| Split | Label | Before LLM | After LLM |
|---|---|---|---|
| dev | MATCH (44) | 23 / 1 / 3 / 17 | 24 / 8 / 3 / 9 |
| dev | NON_MATCH (40) | 0 / 14 / 8 / 18 | 0 / 14 / 8 / 18 |
| dev | UNSURE (16) | 2 / 2 / 5 / 7 | 2 / 2 / 5 / 7 |
| test | MATCH (45) | 20 / 4 / 8 / 13 | 20 / 13 / 8 / 4 |
| test | NON_MATCH (30) | 0 / 17 / 3 / 10 | 0 / 17 / 3 / 10 |
| test | UNSURE (25) | 0 / 5 / 7 / 13 | 0 / 5 / 7 / 13 |

### 3.4 LLM adjudication against the labels

| Split | Adjudicated | ACCEPT | REJECT | ABSTAIN | INVALID | Applied | Valid ACCEPT/REJECT agreeing with label |
|---|---|---|---|---|---|---|---|
| dev | 13 (all MATCH) | 1 (MATCH) | 7 (all MATCH) | 3 (MATCH) | 2 (MATCH) | 8 | 1 of 8 |
| test | 10 (9 MATCH, 1 NON_MATCH) | 0 | 9 (all MATCH) | 1 (NON_MATCH) | 0 | 9 | 0 of 9 |

Across both splits, the model rejected 16 pairs, and the human labelled every one of them MATCH.
It accepted one pair, which was correct. All four abstentions and both invalid responses left the
pair UNRESOLVED, as designed.

### 3.5 Q1 check (work pairs whose only corroborator is a shared venue)

The harness computed corroborators with `Corroboration.of` and `ExactIdRules.verdict` on each work
pair's recorded features. dev: 7 such pairs; test: 14. **None was ACCEPTED**, before or after LLM.
Outcomes and labels:
- dev: REJECTED 2 (NON_MATCH), UNRESOLVED 2 (NON_MATCH), CONFLICT 3 (1 NON_MATCH, 2 UNSURE).
- test: REJECTED 6 (3 NON_MATCH, 3 UNSURE), UNRESOLVED 2 (1 NON_MATCH, 1 UNSURE), CONFLICT 6 (1
  MATCH, 2 NON_MATCH, 3 UNSURE).

Q1 stays carried: it affects 0 accepted pairs in this run.

### 3.6 Representative errors (dev split, after LLM)

The harness selected these deterministically, alternating between categories in candidate-pair-ID
order. Full records are in `phase-05-metrics-dev.json`, `representativeErrors`.

1. `er-pair:7e25c1e2…` RESEARCHER, label MATCH. Score 0.839 (name-only cap); LLM REJECT 0.95
   DIFFERENT_CONTEXT. "Ophir Frieder", Encyclopedia of Database Systems 2018, vs "Ophir Frieder",
   SIGIR 2023 (one record has an ORCID, the other none).
2. `er-pair:cd34ff6b…` RESEARCHER, label MATCH. Score 0.93 (capped); LLM REJECT 0.95
   DIFFERENT_CONTEXT. "Norman C. Beaulieu", WCNC 2009, vs "Norman C. Beaulieu", WCNC 2009: same
   name, same venue, same year.
3. `er-pair:c5a27bd9…` RESEARCHER, label MATCH. Score 0.93; LLM REJECT 0.85 INCOMPATIBLE_NAMES for
   two identical names ("Nicolas N. Baghdadi", IGARSS 2022 and 2020). The reason code contradicts
   the input.
4. `er-pair:dcb416f7…` RESEARCHER, label MATCH. Score 0.891; LLM REJECT 0.90. "W. Bruce Croft",
   SIGIR 2012 vs SIGIR 1999.
5. `er-pair:a2fcb77b…` and `er-pair:e348b52a…` RESEARCHER, label MATCH. "Irena Hajnsek", IGARSS
   (2006 vs 2020; 2017 vs 2021). LLM REJECT 0.95 and 0.90.
6. `er-pair:3440eb88…` RESEARCHER, label MATCH. PROBABILISTIC REJECTED, score 0.312. "Zhiqiang Wu
   0001" (WCNC 2024) vs "Zhiang Wu 0001" (Encyclopedia of Social Network Analysis 2018).
   Different DBLP person names: a doubtful label (section 4).
7. `er-pair:e7f0f01e…` RESEARCHER, label MATCH. EXACT_ID CONFLICT (ID_CONFLICT:ORCID). "Zongwu
   Wang" (ORCID 0009-0003-2157-4927) vs "Zixiu Wang" (ORCID 0009-0002-7363-3530). Different given
   names and different ORCIDs: a doubtful label.
8. `er-pair:39b5f6a4…` and `er-pair:7a4a02ff…` WORK, label MATCH. CONFLICT (ID_CONFLICT:DBLP_RECORD).
   "… Part I." vs "… Part II." (Encyclopedia of Artificial Intelligence 2009): two DBLP records
   for two parts. The system's conflict looks correct, so the label is doubtful.

Pattern: on the dev split, every LLM error is a REJECT of a same-name pair at the same or a related
venue. Each mention record carries only one venue and one year, and the 3B model reads a year gap
or a different topic as "different context". This includes a same-year, same-venue pair (2) and a
reason code that contradicts identical names (3).

## 4. Label-quality caveat

- **Single annotator, fast pass.** No second annotator and no adjudication of disagreements.
- **UNSURE rate.** 41 of 200 (20.5 %): researcher 7 of 114, work 34 of 86 (39.5 %). UNSURE pairs are
  left out of precision, recall, and F1, so the work-pair metrics rest on 52 decisive labels
  (dev 30, test 22).
- **Doubtful labels seen in the dev errors (not changed; for human review only):**
  - `er-pair:e7f0f01e…`: different ORCIDs and given names, labelled MATCH.
  - `er-pair:3440eb88…`: different DBLP person names, labelled MATCH.
  - `er-pair:39b5f6a4…` and `er-pair:7a4a02ff…`: Part I vs Part II works, labelled MATCH.

  If these labels are wrong, part of the measured recall loss on EXACT_ID and PROBABILISTIC
  CONFLICT is label error, not system error. The test split was not mined for errors.
- **Sample, not population.** The gold pairs come from a stratified review queue with unequal
  inclusion probabilities (`review-queue-system-decisions.csv`, `inclusion_probability`). Every
  number above is an unweighted sample statistic, not a population estimate. With 100 pairs per
  split and 22 to 45 MATCH pairs per cell, single pairs move the rates by several points.

## 5. Findings and limitations

1. **Precision is 1.000 on every path and split; no NON_MATCH pair was accepted.** The recall loss
   comes from REJECTED and CONFLICT outcomes on pairs labelled MATCH, and from UNRESOLVED.
2. **LLM adjudication with `qwen2.5:3b` and `adjudicate-v1` hurts recall on the labelled band
   pairs.** It raises coverage (dev 0.583 to 0.679, test 0.693 to 0.813) by converting UNRESOLVED
   MATCH pairs into REJECTED ones: agreement with the labels was 1 of 17 valid ACCEPT/REJECT
   answers. Precision is unaffected because it never accepted a non-match.
   - On these results, applying the model's REJECT decisions in production would be harmful.
   - Any change (prompt, model, input fields such as more venues or years per side, or rejecting
     only on INCOMPATIBLE_NAMES) is a new version and needs new labels for evaluation. This gold
     set is now closed to tuning.
3. **The labelled LLM band is almost all MATCH** (22 of 23 eligible pairs). This is an observation
   only; no threshold was changed.
4. **Work pairs never reach the LLM** (0 eligible). Work recall on test (0.273) is driven by
   EXACT_ID and PROBABILISTIC CONFLICT outcomes on pairs labelled MATCH (8 of 12). Several dev
   examples of this pattern are Part I/Part II records (section 4).
5. **Production workload (documented limitation).** The run has 819,990 LLM-eligible researcher
   pairs; the per-run cap is 300, so almost all stay UNRESOLVED. 861,052 researcher and 42 work
   pairs are UNRESOLVED in the run.
6. **Known limitations carried from Session B:**
   - m1: the config override route. This session used only the committed config, and the hash
     check passed.
   - m2: the smoke cap is per adapter.
   - Q1: work corroborators (section 3.5).
7. **Thresholds** remain PROVISIONAL. No tuning record is written, because no parameter was chosen.

## 6. Reproduce

Run these from the repository root, one sbt command at a time. The `evaluate` modes use no network
port.

```text
sbt "entityResolutionLlm/Test/runMain scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root <repo> --mode validate"
sbt "entityResolutionLlm/Test/runMain scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root <repo> --mode split"
sbt "entityResolutionLlm/Test/runMain scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root <repo> --mode evaluate --split dev"
sbt "entityResolutionLlm/Test/runMain scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root <repo> --mode evaluate --split test --single-test-use confirmed"
```

The outputs go to `target/phase-05-eval/` and can be compared byte for byte with the files in this
directory. Requirements: the ER run directory `target/er-decisions/run=21ef5c6d…`, the pipeline run
under `target/scholarchain-local/`, and the committed adjudication cache. Re-running the test
evaluation recomputes the same numbers. It is not a new use of the test split for tuning.
