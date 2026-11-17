# Phase 6 work order: temporal coauthorship graph and Spark analytics 

Human architect: Uzair Azizuddin. Date: 2026-11-16. Source: `docs/course-spec.md`, "Phase 6".
Mode: LIGHTWEIGHT (contract check as step 1, one review round, one full `sbt check` per step, plain tests).
Cost: $0. No AWS, no network fetches, no LLM calls in this phase.

## Orchestrator procedure

1. Run steps 1, 2, 3a, 3b, 4 and 5 strictly in order, one at a time, each delegated in the foreground to the named agent. Paste this whole work order, plus the prior step reports that a step lists under "Needs", into each subagent prompt. Do not paste summaries or file references in their place.
2. If a step returns BLOCKED-ON, route it to the named owner. After that owner's repair, rerun the blocked step in a fresh context. If the owner is `human`, stop and present the block.
3. After step 5, write `docs/agent-runs/phase-06/agent-report.md` (the step 1, 2, 3a, 3b and 4 final reports, verbatim and in order) and `docs/agent-runs/phase-06/review-report.md` (the step 5 report, verbatim) with the Write tool. Then stop. Write both files in every case, including BLOCKED-ON, FAILED, and REQUEST_CHANGES.
4. If the verdict is REQUEST_CHANGES, stop and present it. The human writes `repair-01.md`, and only the blockers it names get repaired. Minor findings are carried to the known-limitations list.

## Fixed inputs and carried rulings (all steps)

- ER run: sc:run:21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099 (step 6a run; policy er-v1, scoring rules er-rules-2, decision schema match-decision-v4, 4,988,001 decisions, 0 LLM calls), under <ER_RUN_DIR> = target/er-decisions/run=21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099/ (local, not committed). The Hadoop run it consumed is the one recorded in that run's manifest. Read the path from the manifest; never guess it.
- Phase 5 ruling: LLM adjudication is evaluated but NOT applied. UNRESOLVED, REJECTED and CONFLICT decisions never merge researchers. Any decision whose path is LLM-adjudicated is treated as UNRESOLVED.
- Spark reads Hadoop and ER outputs only. It never reparses raw datasets and never reads `evaluation/**` (gold-label rule, `CLAUDE.md`).
- `sparkAnalytics` depends on `core` only. Do not add LLM, AWS SDK or HTTP client libraries to it. No new library dependency without the routing in `docs/agents.md` section 7 (`build-engineer`, then `dependency-updater`).
- Nothing environment-specific or tunable is hardcoded. Paths, windows, iteration caps, sample sizes, seeds, caps and partition counts all come from `config/` (owned by `domain-engineer`).
- Use `testOnly` or `project/test` while working. Run one full `sbt check` at the end of each implementation step and paste its observed tail in the report.

## Step 1: domain-engineer (contract check and contracts)

Territory: `modules/core/**`, `config/**`.

1. Contract check (report only, no code). For every Spark input, state the path pattern, the format, the core record and the schema version, taken from the code and the run manifests. The inputs are: Hadoop work, author-paper, publication-team, coauthor-pair (if any) and enrichment outputs, and ER researcher and work decisions. Answer the identity question explicitly: what a researcher ER decision links (DBLP author mention, DBLP person name, or external author record), and what a researcher is when no link is accepted. Also state which Hadoop output holds coauthorship: the publication-team output (J07 `MentionTeam`, 111,765 teams in the Phase 4 run) or a separate coauthor-pair output (possibly J08), if one exists. Confirm explicitly that it is not the ER match-candidate output (J06 `MentionPairCandidate`, about 4.96M rows). Those rows say two mentions might be the same person. They are not coauthor pairs. The default assumption, if the schemas agree with it, is that the base identity is the DBLP person: the DBLP author name string including its homonym suffix (for example `... 0001`), which DBLP disambiguates itself. Under that assumption ACCEPTED researcher links attach external identifiers and may merge base identities, and nothing else merges. If the schemas contradict this, return `BLOCKED-ON human` with the evidence.
2. Output contracts. Confirm or add versioned core records, with JSON contract tests, for: canonical researcher (with merge status and identity-uncertainty counts), mention-to-researcher resolution (RESOLVES_TO), coauthor edge (with edge ID, window, and a support pointer), coauthor-edge support row (edge ID, work ID, year), researcher metrics (including max-team work IDs and the bridge fields in step 3), component summary, community record, path evidence (per-hop weights, years and representative works), distance estimate, temporal trend row, semantic-context fact records (researcher, community, path, paper/topic), graph run manifest, and load manifest. Changes to existing records are additive or version-bumped. Hadoop and ER must still compile and pass.
3. Time windows. Represent named windows, including an all-years window, so that every metric row carries its window ID and its start and end years. Validation rejects start > end.
4. Stable IDs. Confirm or add deterministic functions, with tests, for: the canonical researcher ID of a merge cluster (validated external ID when the cluster has exactly one, otherwise a versioned ScholarChain identity ID), component ID, community ID, path-evidence ID, and graph run ID (from input run IDs, config hash and graph policy version; no timestamp).
5. Configuration. Add a `spark` section to `config/scholarchain.conf`, with loader and tests. It holds: input paths (overridable by named environment variables, defaults under `target/`), output root (default `target/graph/`), checkpoint dir, partition count, checkpoint interval, windows (default: 4 windows, namely all-years, 1900–2004 (an open start written as a fixed early year), 2005–2014 and 2015–2026; every iterative job runs once per window, so keep the count small), graph policy version `graph-v1`, `maxMergeClusterSize` (default 25; reason: about 1.04M ACCEPTED researcher links chain transitively, so common names such as "Wei Wang" can form very large clusters, and 25 bounds that over-merge; step 4 reports the cluster-size histogram so the human can confirm or change the cap), `temporalDeltaTopK` (default 1000), `representativeWorkCap`, `maxTeamWorkCap`, CC / LPA / k-core iteration caps, path `maxDepth` and `maxSources`, benchmark pair rule (top-K by distinct coauthors, N seeded random pairs, optional explicit pairs, empty by default), and distance-estimate sample size, seed and depth cap.

Done when: the contract-check answers are in the report, new contracts and config are tested, and `sbt check` passes.

## Step 2: build-engineer (local Spark execution wiring)

Territory: `build.sbt`, `project/**` except `Versions.scala`. Needs: step 1 report.

Make `sparkAnalytics` tests and `sparkAnalytics/runMain` able to start a local SparkSession on JDK 17. That means forked JVMs, the `--add-opens` options Spark needs, Provided Spark/Hadoop jars on the run classpath, and bounded driver memory from a documented default or env var. No new dependencies. `verifyHadoopClasspath` and `verifyPlatformPin` must still pass. If this is already in place, change nothing and report the `show` output that proves it.

Done when: the settings are shown and `sbt check` passes.

## Step 3: spark-engineer (pipeline and known-graph tests), in two sub-steps

Territory: `modules/spark/**`. Step 3 runs as two separate delegations in fresh contexts, each ending in `sbt check`:

- **Step 3a** covers jobs 1–4 (identity, coauthor graph, breadth and team size, components), the shared implementation rules, the fixture, the identity tests, and the job 1–4 assertions on the fixture. Needs: step 1 and step 2 reports. Start with a SparkSession smoke test. If it fails for build reasons, return `BLOCKED-ON build-engineer` and do not edit the build.
- **Step 3b** covers jobs 5–11 (paths, communities, bridges, coreness, temporal, facts, export), their fixture assertions, the determinism test, and `modules/spark/README.md` for all eleven jobs. Needs: step 1, 2 and 3a reports. Reuse the 3a fixture and code. Do not rewrite jobs 1–4 unless a defect is found; if one is, fix it with a test.

Implementation rules (both sub-steps):
- DataFrame/Row API with explicit `StructType` schemas (Scala 3 has no derived Spark encoders). Each output table gets a contract test showing that a written row maps to its core record.
- Never collect a node, edge or authorship table to the driver. Allowed collects: aggregates, histograms, top-N with N from config, convergence counters, and reconstruction of one path of length ≤ `maxDepth`.
- Iterative jobs checkpoint every `checkpointInterval` iterations to the configured checkpoint dir. Hitting an iteration cap without convergence is recorded as an invariant result and is never silent.
- Every tie-break is deterministic (smallest ID). Same inputs plus same config give the same logical output.
- One entry point (for example `GraphPipelineMain --config ... [--stages ...]`) runs the jobs below in order and writes the run manifest.

Jobs:

1. **Identity and authorship.** Build the merge graph over base identities using ACCEPTED researcher decisions only, and compute its clusters in Spark. Merge a cluster only if its size is ≤ `maxMergeClusterSize` and no CONFLICT decision joins two of its members. Otherwise leave its members separate and count it as an integrity rejection with a reason code. Clusters with an internal REJECTED pair are merged but counted. Write Researcher (canonical ID, display name, external IDs, merge status, counts of ACCEPTED/UNRESOLVED/CONFLICT decisions touching it), RESOLVES_TO (mention → researcher, decision path, confidence, resolution status), Work (DBLP works), AUTHORED, and Venue (from DBLP). Topic and Institution come only from ACCEPTED links; report their coverage and infer nothing. Hard invariant: every AUTHORED edge points to an existing Researcher and Work.
2. **Coauthor graph per window.** Build coauthor pairs from the Hadoop publication-team records: expand each team into the pairs of its distinct canonical researchers. If step 1 confirmed that a Hadoop coauthor-pair output exists, build them from that output instead. Never build coauthor pairs from ER match candidates (`MentionPairCandidate` / J06). Count and drop self-pairs (two mentions on one work that resolve to the same researcher), canonicalize order with the core rule, and aggregate per window. `jointPublicationCount` is the number of distinct works. First and last year are the min and max over those works. `representativeWorkIds` holds up to `representativeWorkCap` works, most recent first, then by work ID. A coauthor-edge support table lists every (edge, work, year). Window inclusion: a work belongs to a window when its year is in [start, end]. Works with no year are excluded from every window, including all-years, and are counted.
3. **Breadth and team size**, per researcher and window. The team of work w is its set of distinct canonical researchers, and n_w is its size. P_r = works. C_r = distinct coauthors. T_r = Σ(n_w − 1), from team records. A_r = T_r / P_r. M_r = max(n_w − 1), with all work IDs attaining it (sorted, capped at `maxTeamWorkCap`, plus the full count). W_r = Σ jointPublicationCount, from the edge table. W_r equals T_r when every team is fully expanded into pairs, so report the number of researchers where they differ and the cause (for example a Hadoop oversize-team cap). Count works whose distinct-researcher count differs from their mention count. No composite score.
4. **Connected components** per window, using large-star/small-star or min-label propagation. Researchers with no coauthors in the window are singletons. Record component ID and size per researcher. Report the component count, the largest component's size and fraction, the singleton count, and a bucketed size histogram.
5. **Paths** (all-years window). Run bounded BFS by iterative frontier joins over undirected edges, unweighted hops, depth ≤ `maxDepth`, with the deterministic smallest-ID parent. Path evidence for the benchmark pair set gives every hop with weight, years and representative works. "Not connected within maxDepth" is recorded explicitly. Distance estimate: BFS from the configured number of seeded sample sources in the largest component, giving a distance histogram, the estimated average path length and the 90th-percentile effective diameter, with the truncation at the depth cap stated.
6. **Communities** per window. Synchronous label propagation weighted by `jointPublicationCount`. Ties go to the smallest label. Stop at the iteration cap or at zero changes, and report changes per iteration. Write community membership, community size, and cross-community edges. State the limitation that LPA can oscillate and that community IDs are not aligned across windows.
7. **Bridges** per window. Participation coefficient PC_r = 1 − Σ_c (k_rc / k_r)², over distinct coauthors k_r, where k_rc counts the coauthors in community c, own community included. Also cross-community degree and the number of distinct other communities connected. `bridgeScore` = PC_r. Document the limitations: it depends on LPA, it is not path-based (no betweenness in this phase), it is 0 for degree 1, and it should be read alongside C_r.
8. **Coreness** per window, by iterative neighbour h-index (start at degree, then core(v) = min(core(v), h-index of neighbour estimates) until no change, capped).
9. **Temporal.** Write a per-window trend table (researchers, works, edges, mean and max team size, largest-component fraction, community count, mean coreness). This table is the required temporal output. Per-researcher deltas between consecutive dated windows (C_r, A_r, M_r, coreness, PC_r, largest-component membership) cover only the top `temporalDeltaTopK` researchers by all-years C_r, not every researcher. Every row carries its window. State the inclusion rule and the community-alignment limitation.
10. **Semantic-context facts.** Write structured fact records (IDs, metrics, top coauthors, venues, representative works, topics where linked) for researchers, communities, benchmark paths and papers. These are facts only, with no prose and no LLM. Rendering the text is Phase 8 (`rag-engineer`).
11. **Export.** Write partitioned Parquet under the output root following the spec layout (`nodes/type=…`, `edges/type=…`, `metrics/type=…/window=…`, `path-evidence/window=…`, `semantic-summaries/window=…`). Write load manifests for Neptune, DynamoDB, S3 Vectors and S3, each listing tables, paths, schema versions, partition columns, row counts and file SHA-256s. Format conversion and loaders are Phase 7. Write a run manifest: graph run ID, input run IDs and schema versions (fail unless `match-decision-v4` / `er-v1`), config hash, git SHA, windows, algorithm parameters, counters, invariant results, and per-stage metrics (stages, tasks, shuffle read/write bytes, duration) from a SparkListener.

Tests (module tests, local SparkSession):
- A hand-checkable fixture with two dense groups joined by one bridge researcher, a separate small component, a single-author-only researcher, a 4-author paper, a repeated pair across years, and a yearless work. Commit the hand-computed expected values for P/C/T/A/M/W, max-team work IDs, components, shortest paths and "not connected", LPA communities, PC, cross-community degree, and coreness.
- Identity tests: an ACCEPTED merge, UNRESOLVED not merged, a CONFLICT cluster not merged, an oversize cluster not merged, a self-pair after merge dropped, duplicate pairs aggregated, window boundaries, and yearless works excluded.
- A determinism test: two runs on the fixture produce identical sorted output.
- Each test must fail if its behaviour is broken. Assertions that only check for non-null values or non-empty tables do not count.

Documentation: `modules/spark/README.md`. For each job, record inputs and outputs with schema versions, window handling, partition columns, repartition/coalesce, join and broadcast choices, cache and checkpoint decisions, expected shuffle boundaries, driver-memory assumptions, invariants and counters, and every metric definition and limitation listed above.

Done when (3a): jobs 1–4 and their tests are in place, and `sbt check` passes. Done when (3b): jobs 5–11, their tests and the determinism test are in place, the README is written, and `sbt check` passes.

## Step 4: spark-engineer (bounded local run on the real data)

Needs: step 3a and 3b reports. Run the pipeline locally (`local[*]`, configured driver memory) on `<ER_RUN_DIR>` and its Hadoop run. Write no code in this step unless the run exposes a defect. In that case fix it with a test, rerun, and run `sbt check` again.
If the run fails for resources, reduce only the sample sizes or iteration caps through config overrides and record them. If it still fails, return `BLOCKED-ON human` with the evidence.

Report:
- Merge statistics: clusters merged, rejected by size, rejected by conflict, and internal-REJECTED counts.
- The ACCEPTED-link cluster-size histogram (buckets 1, 2, 3–5, 6–10, 11–25, 26–100, 101–1,000, >1,000), the 10 largest clusters (size and a sample display name), and how many researchers and AUTHORED edges the size cap affected. This lets the human judge the default of 25.
- The coauthorship input actually used, with its row count, so the report shows it was the team (or coauthor-pair) output and not J06.
- Per window: researchers, works, AUTHORED and coauthor edges, self-pairs dropped, and yearless works.
- Components: count, largest fraction, and singletons.
- Communities: count and size quantiles.
- p50/p90/p99/max of P, C, A, M, W, coreness and PC.
- Top 10 by C_r and by PC_r (ID and display name).
- The W_r ≠ T_r count with its cause.
- Benchmark path results and the distance estimate.
- The temporal trend table.
- Integrity violations, stage metrics (stages, partitions, shuffle bytes), wall time, and output paths.
- The number of ACCEPTED researcher links (and merged clusters) that join two different DBLP person names which both carry a homonym suffix (for example "Wei Wang 0001" and "Wei Wang 0002"), with 5 examples. The human decides after step 4 whether such links must be blocked.

## Step 5: code-reviewer (one round)

Needs: step 1, 2, 3a, 3b and 4 reports. Review the full Phase 6 diff read-only and return APPROVE or REQUEST_CHANGES. Each finding gets a severity, file and line, a concrete failing input, and its owner. Check in this order:
- Coauthor edges come from publication teams (or the confirmed Hadoop coauthor-pair output), never from ER match candidates.
- No driver collection of graph tables.
- UNRESOLVED, REJECTED, CONFLICT and LLM-path decisions never merge, and the cluster guards work as stated.
- Self-pair, pair-order and duplicate aggregation are correct.
- Metric definitions match this order, including W_r vs T_r.
- Window inclusion and yearless handling are correct.
- Tie-breaks are deterministic.
- Iteration caps and checkpoints are in place, and non-convergence is reported.
- No gold-label or `evaluation/**` reads.
- No LLM, AWS or HTTP clients on the `sparkAnalytics` classpath, and the build changes are confined to step 2.
- Nothing is hardcoded that config should hold.
- Tests would fail if the behaviour were broken.
- The README matches the code.
- Reported numbers match the observed output.

## Out of scope (deferred, recorded as known limitations)

- Bounded EMR Spark run: deferred to the single AWS window (Sat 21 – Sun 22).
- Betweenness, exact or approximate: not computed. The bridge measure is the participation coefficient plus cross-community degree.
- `test-engineer` known-graph and cross-module end-to-end cases: deferred to Phase 11. Known-graph tests are owned by `spark-engineer` in module tests for this phase.
- Prose rendering of semantic summaries: Phase 8. Neptune CSV conversion and loaders: Phase 7.
- A fresh clone cannot rerun the step 4 run without local `target/` Hadoop and ER outputs (same as Phase 5 Session C m1). The committed fixtures do reproduce.

## Phase acceptance criteria

1. Spark performs real distributed transformations and graph analytics, and no complete graph reaches the driver.
2. Distinct coauthor counts, pair weights, team-size metrics, components, paths, communities, PC and coreness pass the hand-checked fixture tests.
3. UNRESOLVED and CONFLICT never merge, and integrity rejections are counted.
4. Every metric row carries an explicit window, and the inclusion rule is documented.
5. Every bridge measure is defined with its limitations.
6. Partitioning and shuffle behaviour are documented in `modules/spark/README.md`.
7. The step 4 run completed on the real ER run, and its outputs, run manifest and load manifests exist under `target/graph/`.
8. `sbt check` passes at the end of steps 1, 2, 3a and 3b (and step 4 if code changed).
9. Coauthor edges are built from Hadoop publication teams (or the confirmed coauthor-pair output), and the step 4 report shows that input and its row count.
10. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after repair.