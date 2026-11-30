# ScholarChain data lineage

Owner: `documentation-engineer`. Date: 2026-11-29. This file traces one fact from a source dataset to an answer. Run IDs,
schema versions and counts are copied from the cited records; none is recomputed here. Large run directories live under
`target/` (gitignored, not committed), so a path under `target/` is evidence of what ran, not a committed file.

## 1. Chain at a glance

```mermaid
flowchart LR
    S[Source dataset and snapshot] --> H[Hadoop J01-J09 run]
    H --> E[ER decisions run er-v1]
    E --> P[Spark graph run: nodes, edges, metrics]
    H --> P
    P --> L[Load files neptune-load-v2, dynamodb, s3]
    P --> F[Fact files]
    F --> M[Embeddings voyage-4 and vector subset]
    L --> N[(Neptune)]
    L --> D[(DynamoDB)]
    L --> B[(S3)]
    M --> B
    N --> Q[Runtime query: templates T1-T9]
    M --> Q
    Q --> V[Evidence bundle, verified claims]
    V --> A[Answer with evidence IDs, explain view]
```

## 2. Stages, outputs, versions and run IDs

| Stage | Input | Output | Schema or policy versions | Run ID or accepted record | Evidence |
|---|---|---|---|---|---|
| Source datasets | DBLP XML release 2026-11-01 (CC0 1.0); OpenAlex snapshot 2026-10-14 (CC0); ORCID Public Data File 2026 (CC0), snapshot date 2026-10-13; Crossref REST API samples (retrieved 2026-11-13, no exact cut-off) | bounded samples and slices, checksums, license records | dataset-manifest schema in `datasets/dataset-manifest.yaml`; DBLP DTD 2023-06-28; Crossref message-version 1.0.0 | slices of 10,000 and 50,000 works (Phase 14 pre-flight) | `datasets/dataset-manifest.yaml`, `datasets/LICENSES.md`, `docs/agent-runs/phase-03/human-gate.md`, `docs/agent-runs/phase-14/human-gate.md` (pre-flight step 0) |
| Hadoop (J01-J09) | raw DBLP XML plus enrichment samples | normalized records, exact-identifier and blocking outputs, mention teams, candidate pairs, reject and counter records | job contracts in `modules/hadoop/JOBS.md`; counters in `modules/hadoop/README.md`, "Counters to watch" | local run `sc:run:7288987e64eabd36a07f251794f939f494a3f96f28513443304aafcac87c59e8` (input to ER and Spark); EMR `emr-7.14.0` runs `2b6bdece...` (10k) and `1d8ad6b1...` (50k) in window 1 | `docs/agent-runs/phase-06/human-gate.md` (starting state), `docs/agent-runs/phase-14/human-gate.md`, `evaluation/results/phase-16/group-5-emr-crosscheck.csv` |
| Entity resolution | Hadoop candidate pairs and match features | match decisions (4,988,001 decisions, 0 LLM calls in the accepted run), review queues | policy er-v1, rules er-rules-2, `match-decision-v4`; adjudication prompt `prompts/entity-resolution/adjudicate-v1.md` | `sc:run:21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099` | `docs/agent-runs/phase-06/human-gate.md` (starting state), `evaluation/entity-resolution/results/phase-05-metrics-test.json`, `docs/evaluation.md` group 1 |
| Spark (jobs 1-11) | Hadoop run plus ER decisions run | canonical researchers, works, venues, topics, institutions; AUTHORED and COAUTHORED_WITH edges per window; researcher metrics; components; communities; paths; bridges; coreness; temporal metrics | canonical-researcher-v3, work-v2, authorship-v2, coauthor-edge-v3, researcher-metrics-v3, community-v1, path-evidence-v1, graph-run-manifest-v1 (full table: `modules/spark/README.md`, "Output layout") | graph run `sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11` (Phase 6 repair 01) | `docs/agent-runs/phase-06/human-gate.md`, `modules/spark/README.md` |
| Load files | Spark graph run | Neptune CSV files, DynamoDB items, S3 files, vector inputs | `neptune-load-v2` (openCypher scalar headers), `dynamodb-items-v1`, `s3-layout-v1`, `load-manifest-v1` | run `e45b5aee...`: 639,637 nodes, 1,961,975 relationships, 19 files; manifest SHA-256 begins `1fc91986` | `docs/agent-runs/phase-09/human-gate.md` (starting state), `evaluation/results/phase-16/group-2-graph-correctness.csv` |
| Fact files and embeddings | Spark graph run | fact files (researcher, community, path, work facts); 313,813 embeddings (Voyage `voyage-4`, 1,024 dimensions, float) | `fact-file-v1`, model version string `voyage-4/1024/float` | fact manifest SHA-256 begins `8b8b145f`; embedding manifest SHA-256 begins `f236fb16` | `docs/agent-runs/phase-08/human-gate.md`, `docs/agent-runs/phase-09/human-gate.md` |
| Vector subset | the embeddings | at most 10,000 vectors, snapshot (11 files) and 10,000 text objects | `s3-vectors-metadata-v2` | subset under `target/vector-subset/run=e45b5aee.../snapshot` locally; uploaded to S3 in AWS window 2 by `SubsetUploadMain` (11 snapshot files and 10,000 texts, 0 failed) | `modules/storage/README.md`, `docs/agent-runs/phase-14/human-gate.md` (window 2 record) |
| Stores | load files | Neptune graph (window 2: nodes 10,661,816 and edges 10,496,456 loader records, 0 errors), DynamoDB items, S3 objects | as above | window 2 load start 2026-11-29T23:24:18Z, status LOAD_COMPLETED | `evaluation/results/phase-16/group-5-neptune-load.csv` |
| Runtime query | question plus the stores | query plan, evidence bundle, answer draft, verified answer, audit record | query-plan-v3, query-evidence bundle, answer-draft-v1, answer-claim-v2, answer-response-v2, query-audit-v3, explain-view-v2, synthesis prompt `synthesis-v4`, planner prompts `planner-v1` and `planner-v2` | window-2 d01 evidence ID begins `sc:evidence:cc0b9bb3` | `docs/agent-runs/phase-14/human-gate.md` (window 2 record), `evaluation/raw/group-4/window2/` |

The counts in the Neptune and graph rows are loader records and file rows. Two different counts for the same load appear in
the records (graph nodes and relationships versus loader records); they are not reconciled here. See
`evaluation/results/phase-16/group-5-neptune-load.csv` and `evaluation/results/phase-16/group-2-graph-correctness.csv`.

## 3. Provenance carried by every derived record

`CLAUDE.md` ("Engineering laws") requires every derived record to carry the source dataset, source identifier, snapshot,
run ID, and policy or model version. In the graph the chain is:

1. A `Work` node carries its DBLP key or DOI. An `AUTHORED` edge links a researcher to a work through an author mention.
2. A `COAUTHORED_WITH` edge (`coauthor-edge-v3`) carries its window, joint work count, first and last year, and representative
   works, and has a support record (`coauthor-edge-support-v1`) that points back to the shared works.
3. An `EntityLinkCache` item (28,765 mentions whose researcher is not UNMERGED) records the identity uncertainty of a mention.
4. A runtime claim cites evidence IDs. An evidence record names the graph run, template, window, source records and the
   prompt and model versions, and the explain view (`GET /v1/explain/{queryId}`) lists the plan, templates and evidence IDs.

Measured checks of this chain (all in `docs/evaluation.md`, group 2): 1,111,186 of 1,111,186 coauthor edges are backed by a shared
work in their window; 20 of 20 sampled edges traced to their works under rule traced-v2 (the first rule scored 0 of 20, kept as a
negative result). Provenance stops at Work nodes with DBLP keys or DOIs, because the local Hadoop output is Snappy-compressed and
no standard-library reader was used (`docs/evaluation.md`, group 2, threats).

## 4. Worked example (window 2, query d01)

Question: the benchmark question `d01` (direct coauthors). Path through the records:

1. The request reached `POST /v1/query` through the ALB and returned HTTP 202, then the job result was fetched
   (`evaluation/results/phase-16/group-5-window2-latency.csv`: query 27,093 ms, async).
2. The workflow resolved the researcher through the graph name lookup, read the coauthor edges of graph run `e45b5aee...`
   from Neptune, and added semantic context from the vector subset.
3. The answer carried 8 verified claims (`evaluation/results/phase-16/group-4-questions-window2.csv`) and the evidence ID
   `sc:evidence:cc0b9bb3...` (`docs/agent-runs/phase-14/human-gate.md`). The evidence endpoint returned 200 for that ID.
4. The numbers in those claims were compared with the load files and the benchmark facts, not with the prompt
   (`docs/evaluation.md`, group 4: 24 of 24 shown identifiers and 13 of 13 shown numbers correct in window 2 across the six questions).

Window-2 service ledgers were deleted at cleanup, so the exact LLM spend of these queries is an estimate (`docs/evaluation.md`, group 5).
