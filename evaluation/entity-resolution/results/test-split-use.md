# Test split use record, Phase 5 gold set

Owner: `entity-resolution-engineer`. This record follows the gold-label rule in `CLAUDE.md`: the
test split is used once, for the reported metrics.

| Item | Value |
|---|---|
| Date of the single test evaluation | 2026-11-16, run started 21:29:10Z and finished 21:29:44Z (UTC) |
| Gold labels | `evaluation/entity-resolution/gold-labels.csv`, frozen in commit `5787e887f502cb22c0c92ff6fe34f6a6df836b29` ("Phase 5: freeze 200 gold labels before Session C (single annotator, fast pass)"); not modified afterwards |
| Split | `evaluation/entity-resolution/splits/phase-05-split.csv` (SHA-256 `659cd1d1d7815ba26d458b7b2e8381e63dff473f5a8d723d1dc904487273986a`), seed `20261116`; test split = 57 researcher + 43 work pairs |
| ER run | `sc:run:21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099` |
| Config | `config/local-placeholders.conf` (file SHA-256 `a124cdd186d0ae87a910de92f9578122154770f2a79b806d88f35791431f0b88`; includes `config/scholarchain.conf`, file SHA-256 `b462cfb17bfd24e91b1a40691752c762aadc9befc3a0c3c7ebd32b835c38b4a0`); entityResolution config hash `sha256:f01f0d80b2994778501b95bd344ca5f8181e6f5fad76e72068437321004604d5`, equal to the run manifest's `configHash` |
| Policy and thresholds | `er-v1`, `er-rules-2`; accept 0.93, reject 0.35, LLM band [0.65, 0.93], `llmMinConfidence` 0.7 (PROVISIONAL) |
| Model and prompt | `qwen2.5:3b@357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b`, `adjudicate-v1` |
| Command | `entityResolutionLlm/Test/runMain scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root /home/rezas/ScholarChain --mode evaluate --split test --single-test-use confirmed` |
| LLM outcomes | from the committed cache only (10 hits, 0 misses, no network port); the 10 test-split responses were obtained in the single adjudication run before any metric was computed |
| Result | `phase-05-metrics-test.json`; summary in `phase-05-evaluation.md` |

## Order of events

1. Labels validated, prompt consistency checked, and split written (no metrics).
2. All 23 LLM-eligible gold pairs (dev and test) adjudicated in one run of 23 live calls. Requests
   carried only the pair's records; that mode reads no label or note.
3. Dev metrics computed once.
4. Test metrics computed once (this record).

## Statement

No parameter was changed after the test results were seen. No parameter was changed after the dev
results were seen either: no threshold, band limit, weight, prompt, model, input field, or
configuration value was tuned or edited in this session. The scoring policy, configuration, prompt,
and adapter are the ones that produced the ER run and the adjudication cache. Because the test
split has now been used for reported metrics, no further tuning will happen on this gold set. More
tuning needs new labels.
