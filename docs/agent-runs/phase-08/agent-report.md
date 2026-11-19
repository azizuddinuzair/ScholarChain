# Phase 8 agent report

Assembled verbatim from agent final reports by the orchestrator (main session), in step order.

## Step 1: domain-engineer (contract check and contracts), run 1

I'm stopping at the contract check, as the work order requires: a manifest contradicts its document selection, so Step 1 is blocked on a human ruling. I wrote no code and changed no file under `modules/core/` or `config/`.

**The contradiction.** The work order says `paper-abstract-v1` has "one per work (123,460)". The accepted run cannot supply that many:
- `load-manifests/s3.json` lists `work-fact` (work-fact-v1) at 223,527 rows over 4 windows. The parquet footers give: all-years 111,765, y1900-2004 13,755, y2005-2014 48,265, y2015-2026 49,742.
- `graph-run-manifest.json` agrees: `works` = 123,460, but `works.all-years` = 111,765 = `teamWorks` = `coauthorInput.J07MentionTeams`.
- The cause is in `modules/core/src/main/scala/scholarchain/core/validation/Validators.scala` (`workFact`, around line 1920): a work fact must have at least one author ID. So the 11,695 works with no mention team have no work-fact row in any window. `yearlessWorksExcluded` is 0, so missing years are not the cause.

"One work fact per work" therefore gives 111,765 paper documents, not 123,460.

**Fields the order needs that the fact tables lack.** These don't block on their own, but they shape the `fact-file-v1` contract:
1. **Identity status:** researcher-fact-v1 has no `mergeStatus` or `identityStatus`. They exist only on the researcher node table (`nodes/type=researcher`, canonical-researcher-v3, 163,717 rows), together with `mergeClusterSize` and `identityConfidence`. The Phase 6 identity-uncertainty rule needs a copy from that table.
2. **Author names:** work-fact-v1 has `authorResearcherIds` but no names. The paper summary's author names need each researcher's `displayName`.
3. **Path hops:** path-fact-v1 has totals only, no per-hop data. Each hop's joint publications and years are in `path-evidence` (path-evidence-v1, 20 rows, column `hops`).
4. **Venue names:** fact rows carry `venueId` only. Names are in `nodes/type=venue` (160 rows).
5. **Window layout:** the parquet stores the window as `windowStartYear`/`windowEndYear` columns, not a nested `window` object.

**Contract-check answers** (paths are under `target/graph/run=e45b…cb11/`)

| documentType | Source table, schema | Rows per window | Docs under the selection | entityId |
|---|---|---|---|---|
| researcher-profile-v1 | `semantic-summaries/type=researcher-fact`, researcher-fact-v1 | all-years 163,717; y1900-2004 22,060; y2005-2014 72,428; y2015-2026 94,088 (total 352,293) | 163,717 | researcherId |
| collaboration-community-v1 | `semantic-summaries/type=community-fact`, community-fact-v1 | all-years 38,304; 6,717; 21,315; 19,198 (total 85,534) | 38,304 (confirmed) | communityId |
| paper-abstract-v1 | `semantic-summaries/type=work-fact`, work-fact-v1 | above | **111,765 (order says 123,460)** | workId |
| collaboration-path-v1 | `semantic-summaries/type=path-fact`, path-fact-v1 | all-years 20 | 20 (14 connected, 6 not connected within depth 6) | pathEvidenceId |
| topic-institution-summary-v1 | `nodes/type=institution` institution-v2; `nodes/type=topic` topic-v2 | 7 (no window); topic 0 | 7 | institutionId |

That is 321,813 documents under the selection as written, or 333,508 if the 11,695 works without authors are added.

Fields a template can use, per table:
- **researcher-fact:** displayName, dblpPersonNames, externalIds, publicationCount, distinctCoauthorCount, averageCoauthorsPerPaper, maximumCoauthorsOnOnePaper, weightedDegree, componentId, componentSize, communityId, coreness, participationCoefficient, topCoauthors, topVenues, representativeWorkIds, topicIds, institutionIds.
- **community-fact:** memberCount, topMembers, topVenues, topicIds, representativeWorkIds, crossCommunityEdgeCount.
- **path-fact:** sourceResearcherId, targetResearcherId, status, hopCount, researcherIds, displayNames, totalJointPublicationCount, firstCollaborationYear, lastCollaborationYear, representativeWorkIds.
- **work-fact:** title, year, venueId, authorResearcherIds, teamSize, topicIds.
- **institution:** name, rorId, countryCode.

All entity IDs are Spark stable IDs. Sampled from the Phase 7 Neptune CSVs of the same run:
- Researchers: 128,145 `sc:researcher:sc-id-v1:<hex>`, 35,497 `orcid:`, 75 `openalex:A` (total 163,717).
- Works: 119,104 `doi:`, 4,356 `dblp:`.
- Institutions: 7 `openalex:I…`.
- Communities and paths use `sc:community:<hex>` and `sc:path-evidence:<hex>` by validator.

All of these pass `IdFormats.isEntityId`, which `VectorKey.of` uses. For Step 2: the Hadoop run is `sc:run:7288987e64eabd36a07f251794f939f494a3f96f28513443304aafcac87c59e8` and the ER run is `sc:run:21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099`. The graph run has no failed invariants.

**Decision needed from you:**
- **(a)** Accept 111,765 paper documents, one per all-years work fact, and drop the works without authors. This is my recommendation: those works have no authors, so a summary of them would be thin.
- **(b)** Also render the 11,695 works without authors from the work node table (work-v2: title, year, venueId, publicationType). This needs a second row type in `fact-file-v1`.

Also confirm that `fact-file-v1` rows may copy fields from the other tables of the same graph run, not only the fact tables:
- `mergeStatus`, `identityStatus`, `mergeClusterSize` and `identityConfidence` from the researcher node table;
- author display names for works;
- hops from `path-evidence`;
- venue names from the venue node table.

```text
STATUS: BLOCKED-ON
OWNER: domain-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 1 (contract check and contracts)
FILES CREATED: none in the repository (one read-only helper outside it: /tmp/claude-1000/-home-rezas-ScholarChain/702e63ab-bfa9-478d-beea-d9b133439377/scratchpad/pqrows.py, a Parquet footer row counter)
FILES MODIFIED: none
COMMANDS RUN: ls/find on modules/core and config; reads of config/scholarchain.conf and the core storage, wire and graph sources; python3 -I reads of load-manifests/s3.json and graph-run-manifest.json; python3 -I pqrows.py on researcher-fact, community-fact, path-fact, work-fact, nodes/type=institution, topic, work, researcher, and path-evidence; cut/sort/uniq over the Phase 7 Neptune node CSVs under target/load/run=e45b…cb11/; free -h (Mem 7.8Gi total, 4.8Gi available; Swap 8.0Gi, 8.0Gi free)
TEST RESULTS: not run (no source change, because the step stopped at the contract check as the work order requires)
VALIDATION RESULTS: sbt check not run in this run, so Step 1 is not COMPLETE. Contract check: researcher 163,717, community 38,304, path 20, institution 7, topic 0 match the order; paper 111,765 contradicts the order's 123,460 (manifest evidence above). All entityIds are stable ID forms accepted by IdFormats.isEntityId.
ASSUMPTIONS: Per-window row counts come from Parquet footers and match the s3.json totals and the graph-run-manifest counters exactly. Uniqueness of entityId per all-years row relies on the Phase 6 validators and the equal counters (researchers.all-years, communities.all-years, works.all-years); individual IDs were not read from Parquet.
RISKS: The researcher-profile identity rule, paper author names, path hop details and venue names cannot come from the fact tables alone. fact-file-v1 must copy from the researcher node, path-evidence and venue node tables of the same graph run, or the templates in Step 4 cannot meet the order.
MANUAL ACTION REQUIRED: The human chooses (a) 111,765 paper documents (one per all-years work fact, works without authors dropped) or (b) also render the 11,695 works without authors from work-v2 nodes, and confirms that fact-file-v1 rows may copy mergeStatus, identityStatus, mergeClusterSize and identityConfidence from nodes/type=researcher, author display names, hops from path-evidence, and venue names from nodes/type=venue.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: Work order: "paper-abstract-v1: one per work (123,460)" and "If a manifest contradicts this order, return BLOCKED-ON human with the evidence." load-manifests/s3.json: work-fact work-fact-v1 rowCount 223527 (partition window). Parquet footers: window=all-years 111765, y1900-2004 13755, y2005-2014 48265, y2015-2026 49742. graph-run-manifest.json counters: works 123460, works.all-years 111765, teamWorks 111765, coauthorInput.J07MentionTeams 111765, yearlessWorksExcluded 0. Validators.workFact requires non-empty authorResearcherIds, so the 11,695 works without a mention team have no work-fact row.
NEXT GATE: The human rules on the paper-document count and the fact-file-v1 source tables; then Step 1 reruns in a fresh context (contracts, embedding config, sbt check).
```

# Repair 01

## Step 1: domain-engineer (contract check and contracts), rerun with H1 and H2

I've written the Phase 8 contracts and the embedding configuration, applying rulings H1 and H2, and the full `sbt check` passes (observed output below). No Voyage call was made, no secret or key file was read, and nothing was committed.

**Contract-check answers (re-confirmed with H1 and H2 applied)**

Paths are under `target/graph/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/`. Read paths, schema versions and row counts come from `load-manifests/s3.json`; per-window counts come from the Parquet footers in run 1.

| documentType | Main table, schema | Rows per window | Documents | entityId |
|---|---|---|---|---|
| researcher-profile | `semantic-summaries/type=researcher-fact`, researcher-fact-v1 | all-years 163,717; y1900-2004 22,060; y2005-2014 72,428; y2015-2026 94,088 | 163,717 | researcherId |
| collaboration-community | `semantic-summaries/type=community-fact`, community-fact-v1 | all-years 38,304; 6,717; 21,315; 19,198 | 38,304 | communityId |
| paper-abstract | `semantic-summaries/type=work-fact`, work-fact-v1 | all-years 111,765; 13,755; 48,265; 49,742 | 111,765 (H1) | workId |
| collaboration-path | `semantic-summaries/type=path-fact`, path-fact-v1 | all-years 20 | 20 | pathEvidenceId |
| topic-institution-summary | `nodes/type=institution` institution-v2 (7); `nodes/type=topic` topic-v2 (0) | no window | 7 + 0 | institutionId / topicId |

- **Total:** 321,813 documents, matching H1.
- **Other tables the fact files copy from (H2), all from the same run:**
  - `nodes/type=researcher` (canonical-researcher-v3, 163,717 rows)
  - `nodes/type=venue` (venue-v2, 160 rows)
  - `path-evidence` (path-evidence-v1, 20 rows)
- **Fields a template can use:**
  - Researcher: every researcher-fact field, plus mergeStatus, identityStatus, mergeClusterSize and identityConfidence.
  - Community: every community-fact field, plus venue names.
  - Paper: title, year, venueId, the first 25 author names with their IDs, the total author count, team size, topicIds, and the venue name.
  - Path: every path-fact field, plus per-hop endpoints, edge ID, joint publication count, years and representative works.
  - Institution: name, rorId, countryCode.
- **Entity IDs:** every one is a Spark stable ID and passes `IdFormats.isEntityId`, which `VectorKey.of` requires.
- **Runs for Step 2:** the Hadoop run is `sc:run:7288987e…c87c59e8` and the ER run is `sc:run:21ef5c6d…f27ac099`.
- No manifest contradicts the order after H1.

**Contracts** (`modules/core/.../semantic/`, `.../embedding/`)
- **`fact-file-v1`:** one JSONL file per document type, at `run=<graph hex>/<documentType>.jsonl`, sorted by entityId.
  - Each row embeds its source record unchanged and validates it with that record's own validator.
  - Copied fields are checked for consistency. A path's hops must join consecutive researchers, their joint counts must sum to the fact's total, and their years must span exactly the fact's first and last years.
  - A paper row's authors must be exactly the first 25 IDs in `authorResearcherIds`, and its `authorCount` must equal `teamSize`.
  - Row provenance must have the same run ID as the embedded record and include all of its sources.
  - `ResearcherIdentityFacts.fullyResolved` encodes the Phase 6 rule: true only for MERGED or UNMERGED with ACCEPTED status.
- **`fact-files-manifest-v1`:** must list one file per type, every source table with its schema version and the files verified against `s3.json`, and exactly the 16 field sources in `FactFileContract.RequiredFieldSources`.
- **`semantic-document-v1`:** the work order's fields plus three I added: `sourceDataset`, `embeddingModelVersion` and `provenance`.
  - Validation recomputes the text hash and the vector key, so a changed text cannot keep its key.
  - It also requires provenance run ID = graphRunId, promptVersion = templateVersion, and modelVersion = the embedding model version.
  - `textLocation` gives `texts/<index>/run_id=<graph hex>/<sha>.json`, and `vectorMetadata` builds validated s3-vectors-metadata-v1 metadata.
- **`embedding-run-manifest-v1` and `spend-ledger-v1`:**
  - Validation checks the run-ID formula, the model-version rule, totalTokens ≤ tokenCap, and that dollar amounts follow the cost rule.
  - `validateLedger` checks the sequence, running token sums and non-decreasing times; `manifestAgreesWithLedger` checks the manifest totals against the ledger.
  - Ledger lines carry no text, key or header.
- **`Embedder` port:** `embed(texts, inputType)` returns vectors plus token usage, or a Transient or Permanent failure. There is no HTTP in core.
  - `Embedder.checkBatch` checks the vector count, dimension, finite values and usage.
  - `HashingEmbedder` is a deterministic fake whose model version must start with `fake:`.
  - `EmbeddingCost.dollars` = max(0, tokens − free allowance) × price / 1,000,000.

**Formulas and sample output**
- Embedding model version = provider prefix + `<model>/<dimension>/<dtype>`. The prefix is empty for Voyage (`voyage-4/1024/float`), `fake:` for the fake, and `bedrock:` for Bedrock, so fake vectors can never share a key with real ones.
- `EmbeddingRunId.of(graphRunId, factFilesManifestSha256, templateVersion, embeddingModelVersion)` = `sc:run:` + hash(`scholarchain:embedding-run`, …). It has no clock or attempt input, so a resumed run keeps its ID. The golden value `sc:run:1a1e1dd7…235d59` matches the independent Python generator.
- The vector key formula is unchanged from Phase 7. Golden sample: `sc:vector:48ffd2e7…edc6c8`.
- Researcher-pair ordering and the time-window rules are unchanged.
- Sample serialized records are the frozen fixtures in `modules/core/src/test/resources/wire/` (listed below).

**Configuration (config-v6)**
- `config/scholarchain.conf` gains an `embedding` section with the work order's values; every key in it is file-only. It also gains `embeddingOutput`, whose two roots can be overridden by `SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT` and `SCHOLARCHAIN_FACT_FILE_ROOT`.
- Precedence is unchanged: environment variables, then the selected file, then its defaults.
- **New security rule:** environment variables whose names look like secrets (`*_API_KEY`, `*_TOKEN`, `*_SECRET`, …) are never offered to `${?VAR}` substitution, and `apiKeyEnvVar` must be such a name. So no config file can copy the key into a setting; a test checks this.
- Bedrock loads, but `requireAdapter` refuses it with a "Phase 9" message.
- The Voyage dimension must be 256, 512, 1024 or 2048. The endpoint must be https, with http allowed only for a loopback host. Cross-checks:
  - per-request tokens ≤ the tokens-per-minute throttle
  - conservative chars per token ≤ typical
  - maximum backoff ≥ base backoff
  - a maximum-length text fits in one request
  - the output roots stay apart from each other, the Spark root and the load root

**Decisions for the orchestrator or human**
1. **Researcher names in profiles:** H2 does not allow copying coauthor or venue *names* into researcher profiles, so profiles can show those as IDs only. I followed H2 literally.
2. **Paper author order:** it comes from `work-fact.authorResearcherIds`, which is already in first-author-position order, so the contract does not list an AUTHORED-table join.
3. **Two embedding model settings:** `models.embeddingModel` (variable `SCHOLARCHAIN_EMBEDDING_MODEL_ID`) still exists alongside the new `embedding.model`. Removing it would break other modules' test fixtures, so I propose reconciling it in Phase 9.
4. **Graph run ID on a rerun:** moving to config-v6 changes the Spark config hash, so a fresh graph run would get a new ID. The same was already true after the config-v5 change in Phase 7; the accepted run is read, not recomputed.

```text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 1 (contract check and contracts), rerun after repair-01 (rulings H1 and H2)
FILES CREATED: /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/semantic/FactFile.scala; /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/semantic/SemanticDocument.scala; /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/embedding/Embedder.scala; /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/embedding/EmbeddingRecords.scala; /home/rezas/ScholarChain/modules/core/src/test/scala/scholarchain/core/SemanticTestData.scala; /home/rezas/ScholarChain/modules/core/src/test/scala/scholarchain/core/SemanticContractsSuite.scala; /home/rezas/ScholarChain/modules/core/src/test/scala/scholarchain/core/EmbeddingConfigSuite.scala; /home/rezas/ScholarChain/modules/core/src/test/resources/wire/{fact-file-v1-researcher-profile,fact-file-v1-collaboration-community,fact-file-v1-paper-abstract,fact-file-v1-collaboration-path,fact-file-v1-topic-institution-summary,fact-files-manifest-v1,semantic-document-v1,embedding-run-manifest-v1,spend-ledger-v1}.json
FILES MODIFIED: /home/rezas/ScholarChain/config/scholarchain.conf; /home/rezas/ScholarChain/config/local-placeholders.conf (comment only: key variable name, no value); /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/config/{ConfigKeys,ConfigLoader,ScholarChainConfig}.scala; /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala (EmbeddingRunId); /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/storage/VectorMetadataContract.scala (VectorDocumentType JSON codec; s3-vectors-metadata-v1 unchanged); /home/rezas/ScholarChain/modules/core/src/main/scala/scholarchain/core/wire/SchemaVersions.scala; /home/rezas/ScholarChain/modules/core/src/test/resources/golden/ids.py (Phase 8 golden values, print only); /home/rezas/ScholarChain/modules/core/src/test/scala/scholarchain/core/ConfigLoaderSuite.scala
COMMANDS RUN: grep/find/read of core, config and spark sources; python3 -I reads of graph-run-manifest.json and load-manifests/s3.json; python3 -I modules/core/src/test/resources/golden/ids.py; sbt core/compile (twice, first failed on an IArray null check, fixed); sbt core/testOnly on the affected suites (three runs: compile error from a name clash, fixed; 2 failures from cascading root-separation errors, fixed; then 101/101 passed); nohup sbt check > target/p08-step1-domain-check.log (PID 42326) with five bounded waits; free -h at each wait
TEST RESULTS: sbt check [success] Total time: 697 s, completed Nov 18, 2026, 7:44:06 PM. Per-project totals: 92 (1 ignored), 95, 333, 62, 111, 183, 119; 0 failed. SemanticContractsSuite 25/25, EmbeddingConfigSuite 14/14, ConfigLoaderSuite 76/76, StorageConfigSuite 11/11, WireSuite 66/66.
VALIDATION RESULTS: scalafmt check passed; verifyHadoopClasspath OK (no AWS SDK, hadoop-aws, or LLM client libraries); verifyPlatformPin OK (27 classpaths); markTestRun updated .claude/.last-test-run. Lowest memory observed: 785Mi available + 6.9Gi free swap, above the 1 GiB floor. Contract check: 321,813 documents (163,717 / 38,304 / 111,765 / 20 / 7 + 0); all entity IDs are Spark stable IDs.
ASSUMPTIONS: Institution and topic rows carry the all-years window ID (selectedWindowId) because vector keys need a window; texts are keyed by graph run ID (stable across embedding resumes) and vector metadata runId is the embedding run ID; manifest totals cover the whole ledger of an embedding run across resumes; paper author order comes from work-fact authorResearcherIds (already first-author-position order); MaxAuthorNames = 25 is a fact-file-v1 contract constant (ruling H2), not configuration.
RISKS: models.embeddingModel and embedding.model coexist until Phase 9; config-v6 changes the Spark configHash input, so a fresh graph rerun would get a new graph run ID (same situation as after config-v5); researcher profiles cannot show coauthor or venue names under H2 (IDs only); EmbeddingCost ignores tokens the account used outside ScholarChain (3 free tokens so far).
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 2 (spark-engineer): fact-files stage and the J08 pair cross-check, with this report pasted in.
```

## Step 2: spark-engineer (fact files and the Hadoop pair cross-check)

Step 2 is done. Both real outputs exist, the J08 cross-check agrees with the graph exactly, and the full `sbt check` passed in this run (716 s; observed tail below). No Voyage or AWS call was made, nothing was committed, and nothing was deleted.

**Fact files** (`--stages fact-files`, 41.6 s wall time)
- Output folder: `/home/rezas/ScholarChain/target/facts/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/`

| File | Rows | Bytes | SHA-256 |
|---|---|---|---|
| researcher-profile.jsonl | 163,717 | 367,979,050 | 6d0e9578fc549480b4dd96b18488f60dbf8278221c86fefe8f444f7241a77245 |
| collaboration-community.jsonl | 38,304 | 68,236,350 | 8fe3179bb78771fbb3aca8a51eb11adfcd238ad212a992d498cdaf9bc490e16f |
| paper-abstract.jsonl | 111,765 | 197,775,237 | 41d2d6267cd278ecb894d10d1ef60d64f98cefda71be56b4aa58411d40daae06 |
| collaboration-path.jsonl | 20 | 51,102 | 66b44e572985cbf1cec6be5b0f4527bc3f54581db17a991ba42ae17f5d0b54bb |
| topic-institution-summary.jsonl | 7 (+0 topics) | 6,576 | c2e88671adca3091e3227bd1a13dc629dbc40c20e261e4bf580414038216154d |
| fact-files-manifest.json | | 24,560 | 8b8b145f3e2585aab46c65dea72d6e88bee391ea8d976a57997ed487c78233ec |

- **Counts:** these are exactly the 321,813 documents ruling H1 expects.
- **Source tables:** all 9 were checked against `s3.json` before any row was read: 65 files by size and SHA-256, and each table's row count. They are the 6 fact tables plus the 3 H2 join tables (researcher, venue, path-evidence).
- **Independent check:** a separate read-only scan confirmed every file's row count and SHA-256, and that rows are sorted by entityId with no duplicates. It also found:
  - 43,898 researcher profiles whose identity is not fully resolved, so the uncertainty fields reach those profiles.
  - 51 papers with more than 25 authors (largest 62); each lists exactly 25 names plus the full count.
  - 3,283 papers with no venue name, all because the work has no venue; no venue ID lacked a venue node.
  - 41 hops across the 20 paths.

**J08 pair cross-check** (`--stages pair-crosscheck`, 31.8 s wall time)
- Output: `/home/rezas/ScholarChain/target/crosscheck/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/pair-crosscheck.json`, 2,707 bytes, SHA-256 56e88655952789b915c830b077197063ab58f1143b2e4f405ec1a15157e5ea09.

| Measure | Value |
|---|---|
| J08 pairs read (equals the Hadoop run's own record count) | 745,495 |
| Pairs with an unresolved mention | 0 |
| Self-pairs dropped (the graph's own counter also says 41) | 41 |
| Pairs from yearless works, outside the all-years window | 0 |
| Distinct (pair, work) keys, J08 side and Spark side | 745,275 and 745,275 |
| Keys only in J08 / only in Spark | 0 / 0 |
| Researcher pairs (J08) and all-years edges (Spark) | 547,035 and 547,035 |
| Edges whose jointPublicationCount differs | 0 |
| Works whose pair count does not match their team size | 0 |

- **Largest team checked:** `doi:10.1109/igarss52108.2023.10281729`, 62 authors, 1,891 pairs. Both sides have the same 1,891 keys.
- **Examples:** none to show; every disagreement list is empty, and `agreement` is true.
- The check only reads J08 for comparison. Coauthor edges are still built only from J07 teams.

**Two changes to Phase 7 code you should know about**
- `LoadFilesJob.openSource` now takes the list of tables to open (the default is the old Phase 7 list), so both new stages reuse the same checked read. `LoadFilesSuite` still passes.
- Three helpers in `GraphInputs` (finding the Hadoop run, reading its manifests) were made visible inside the Spark module so the cross-check can reuse them.

**Decisions for you**
- **Cross-check output folder:** there is no config key for it, so I added a `--crosscheck-root` option that defaults to `target/crosscheck` (the path the work order names). If you want it in config, `domain-engineer` would need to add the key.
- **No core contract for the cross-check file:** `pair-crosscheck-v1` is a format I defined inside the Spark module, not a versioned contract in core. The fact files and their manifest do use the step 1 core contracts.

**Limits**
- The Hadoop run stores an order-independent digest of the J08 output that I did not recompute. J08 is instead checked by record count, schema version and run ID on every row; the digest is copied into the result.
- During the cross-check, Spark automatically copied one join table (the mention-to-researcher mapping, about 45 MB) to the driver to speed up the join. That is not the graph and nothing is collected on purpose, but it is driver memory.

```text
STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 2 (fact files and the Hadoop J08 pair cross-check), with repair-01 rulings H1 and H2
FILES CREATED: /home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/FactFilesJob.scala; /home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/PairCrosscheckJob.scala; /home/rezas/ScholarChain/modules/spark/src/test/scala/scholarchain/spark/FactFilesSuite.scala; /home/rezas/ScholarChain/modules/spark/src/test/scala/scholarchain/spark/PairCrosscheckSuite.scala
FILES MODIFIED: /home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/LoadFilesJob.scala (openSource takes the table list; SourceRun carries the graph run manifest and s3.json table entries); /home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/GraphInputs.scala (manifest, locateHadoopRun, hadoopOutputCounts made private[spark]); /home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/GraphPipelineMain.scala (stages fact-files and pair-crosscheck, --crosscheck-root); /home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/Schemas.scala (mention-pair-candidate-v1 Spark schema); /home/rezas/ScholarChain/modules/spark/README.md
COMMANDS RUN: read-only inspection (ls, grep, sed, python3 -I reads of s3.json, graph-run-manifest.json, run-outputs.json); sbt -batch sparkAnalytics/compile (success); nohup sbt testOnly FactFilesSuite PairCrosscheckSuite LoadFilesSuite > target/p08-step2-testonly.log (PID 101984; 34/35, my wrong hand count of 20 researchers, the fixture has 21; test fixed); nohup sbt testOnly FactFilesSuite > target/p08-step2-testonly2.log (PID 108875; 15/15); nohup sbt runMain GraphPipelineMain --stages fact-files ... --master local[2] with SCHOLARCHAIN_SPARK_DRIVER_MEMORY=3g, SPARK_LOCAL_DIRS and SCHOLARCHAIN_SPARK_CHECKPOINT_DIR under target/ > target/p08-s2-fact-files.log (PID 114445); python3 -I read-only check of the fact files; nohup sbt runMain GraphPipelineMain --stages pair-crosscheck ... > target/p08-s2-pair-crosscheck.log (PID 116439); nohup sbt -batch check > target/p08-step2-spark-check.log (PID 118328, six bounded waits); free -h at every wait
TEST RESULTS: sbt check [success] Total time: 716 s (0:11:56.0), completed Nov 18, 2026, 8:35:55 PM. Per-project totals: 92 (1 ignored), 95, 333, 62, 119, 183, 132 (sparkAnalytics: was 111, plus 15 FactFilesSuite and 6 PairCrosscheckSuite); 0 failed.
VALIDATION RESULTS: scalafmt check passed within sbt check; verifyHadoopClasspath OK (no AWS SDK, hadoop-aws, or LLM client libraries); verifyPlatformPin OK (27 classpaths); markTestRun updated .claude/.last-test-run. Fact files: 163,717 / 38,304 / 111,765 / 20 / 7 rows = 321,813 (H1); manifest SHA-256 8b8b145f3e2585aab46c65dea72d6e88bee391ea8d976a57997ed487c78233ec; independent scan confirmed rows, SHA-256, sort order and uniqueness; 9 source tables (65 files) verified against s3.json; counters worksWithVenueIdButNoVenueNode = 0, pathFactsOutsideSelectedWindow = 0. Cross-check: 745,495 J08 pairs read; 41 self-pairs dropped (graph counter 41); 0 unresolved; 0 outside window; 745,275 distinct keys on each side; 0 only in J08; 0 only in Spark; 547,035 pairs on each side; 0 jointPublicationCount differences; 0 pair-count mismatches per work; largest team 62 (doi:10.1109/igarss52108.2023.10281729, 1,891 keys on each side); agreement true; result SHA-256 56e88655952789b915c830b077197063ab58f1143b2e4f405ec1a15157e5ea09. Wall time: fact-files 41.6 s, pair-crosscheck 31.8 s. Lowest available memory observed: Spark runs 5.3Gi available at the wait points; sbt check 1.3Gi available + 6.5Gi free swap (above the 1 GiB floor).
ASSUMPTIONS: The all-years window ID comes from config spark.allYearsWindowId and is checked against the graph run manifest's windows (it must be listed and cover the others); row provenance is the embedded record's provenance with schemaVersion fact-file-v1, as the step 1 contract and its fixtures require; works from yearless teams fall outside the all-years window on the J08 side, matching the Phase 6 window rule (0 such works in the real data); pair-crosscheck-v1 is a format internal to the Spark module, not a core contract; --crosscheck-root defaults to target/crosscheck because no config key exists.
RISKS: The J08 digest in run-outputs.json is order-independent and was not recomputed; J08 is checked by record count, schema version and run ID instead, and the digest is copied into the result. Spark's automatic broadcast join sent the mention-to-researcher mapping (about 25 MB in task results) to the driver during the cross-check; this is not the graph and nothing is collected on purpose. No config key holds the cross-check folder (a domain-engineer item if wanted).
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 3 (storage-engineer): local stores and the embedding batch runner, with the step 1 report pasted in; Step 4 (rag-engineer) reads the fact files at /home/rezas/ScholarChain/target/facts/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/
```

## Step 3: storage-engineer (local stores and the embedding batch runner)

I've finished Step 3: the local stores and the embedding batch runner are written and tested, and the full `sbt check` passed in this run in 713 s, with output observed in `target/p08-step3-storage-check.log`. No Voyage or AWS call was made, nothing was deleted, and nothing was committed.

**What there is now**
- **Local object store:** a directory that mirrors bucket keys (`<root>/rag/texts/...`), with the SHA-256 and provenance in a small file beside each object. It behaves like the fake and like S3 under the existing port: an identical re-put is Unchanged, a different object under an existing key is a Conflict, and reads check the SHA-256.
- **Local vector store:** per index, little-endian float32 vectors, a metadata JSONL and a key index. Queries are exact cosine top-K (ties broken by key), top-K is at most 30, and filters accept filterable keys only. A changed vector under an existing key is a Conflict, and the backend also refuses to overwrite on its own. If a write is interrupted, the uncommitted tail is cut off before the next write; committed data is never touched.
- **Vector port change:** `VectorStore` gained `getMetadata(index, keys)` (at most 100 keys, no vector data), used to skip documents that are already embedded. The live S3 Vectors backend asks for metadata only. No other module implements the port, so nothing else breaks.
- **`EmbeddingBatchRunner`:** it uses only the core `Embedder` port plus the object and vector store ports.
  - **Checks before any request:** every document is validated first, and any refusal means zero calls. A stored key whose metadata names a different text hash is refused as a forged collision.
  - **Resume:** documents whose vector key is already stored are skipped.
  - **Request limits:** requests stay within the configured input and token limits and never mix indexes.
  - **Token cap:** checked before every attempt (characters / 3) and after every response (usage-reported tokens). It covers the whole run across resumes.
  - **Throttle and retries:** a 60-second window enforces the throttle. Transient failures get full-jitter backoff that honours Retry-After up to 20 s; permanent failures stop the run and are recorded.
  - **Writes:** each attempt gets a spend-ledger line, written before its texts and vectors. Each run writes a new `manifests/attempt=NNN/` holding the validated manifest and the RunLedger rows.
- **Dry run:** takes no embedder at all, so it cannot make a call, and writes nothing. Per index and in total it reports documents, already embedded, pending characters, conservative and typical tokens, requests (packed exactly as the run packs them), seconds at the throttle, and dollars beyond the free allowance.

**Run root layout:** `objects/`, `vectors/`, `spend-ledger.jsonl`, `manifests/attempt=NNN/` and a `.lock` file. Text objects hold `{"textHash","renderedText"}` only, so two documents with identical text share one object instead of conflicting.

**Things Step 4 (rag-engineer) needs to know**
1. The runner needs a RAG bucket name to build `textS3Uri`. That bucket comes only from an environment variable and is unset locally, so `EmbedMain` has to supply a name; I did not hardcode one.
2. The document source is read twice (a check pass, then a write pass) and must give the same documents in the same order both times.
3. If step 6 appends query-embedding lines to the same spend ledger after the manifest is written, the manifest and ledger totals will no longer agree. A separate ledger or embedding run for queries avoids that.

**Throughput:** I have not measured it on real data, because Step 3 makes no real run. The check pass and the local writes are linear; the paid run will be paced by the throttle and Voyage's latency.

**Open risks**
- If writing a request's texts or vectors fails after the tokens are paid, those documents are embedded again on resume, and the run stops at that request.
- If a response arrives but fails validation, its tokens are not recorded: the ledger contract requires 0 tokens for a failed request. That stops the run, so it can happen at most once per run.
- Text objects are not fsynced one by one: a process crash is covered, but an OS crash could lose recent ones.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 3 (local stores and the embedding batch runner), with repair-01 (H1, H2) and the Step 1 report (domain-engineer, rerun, COMPLETE)
FILES CREATED: /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/objectstore/LocalObjectBackend.scala; /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/LocalVectorBackend.scala; /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/embedding/EmbeddingBatchRunner.scala; /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/embedding/SpendLedger.scala; /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/embedding/SemanticTextObject.scala; /home/rezas/ScholarChain/modules/storage/src/test/scala/scholarchain/storage/LocalStoresSuite.scala; /home/rezas/ScholarChain/modules/storage/src/test/scala/scholarchain/storage/EmbeddingBatchRunnerSuite.scala
FILES MODIFIED: /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/VectorStore.scala (getMetadata on the port, CheckedVectorStore, and VectorBackend default); /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/S3VectorsBackend.scala (getMetadata override, returnData=false); /home/rezas/ScholarChain/modules/storage/README.md (Phase 8a section)
COMMANDS RUN: grep/find/sed reads of storage, core and config; sbt -batch storage/compile (success); sbt -batch "storage/testOnly LocalStoresSuite EmbeddingBatchRunnerSuite" twice (first: 1 failure from duplicate test texts across indexes, test data fixed; second: 23/23 passed); sbt -batch storage/test (115 passed, 1 ignored); nohup sbt -batch check > target/p08-step3-storage-check.log 2>&1 & (PID 181985), 5 bounded waits (timeout 160 tail --pid) with free -h each time
TEST RESULTS: sbt check [success] Total time: 713 s (0:11:53.0), completed Nov 18, 2026, 9:31:33 PM. Per-project totals: 115 (1 ignored), 95, 333, 62, 132, 183, 119; 0 failed; 0 "==> X" lines in the log. New: LocalStoresSuite 11/11, EmbeddingBatchRunnerSuite 12/12.
VALIDATION RESULTS: scalafmt check passed; verifyHadoopClasspath OK (no AWS SDK, hadoop-aws, or LLM client libraries; hadoop Compile 17 entries, 0 forbidden); verifyPlatformPin OK (27 classpaths); markTestRun updated .claude/.last-test-run. Lowest memory observed during sbt check: 992Mi available + 6.5Gi free swap (above the 1 GiB floor). No new library; storage still depends on core only.
ASSUMPTIONS: The text object body is {"textHash","renderedText"} (text-dependent only), with provenance runId = graph run, schemaVersion = template version, source = fact-files/run=<hex>/<documentType>.jsonl. IndexInputCount follows the core doc: alreadyEmbedded = stored by another embedding run; embedded = stored by this run in any invocation. The token cap bounds the whole run's ledger, across resumes. The RunLedger manifest row is emitted only when the run is COMPLETED (it is IF_NOT_EXISTS in DynamoDB); rows go to manifests/attempt=NNN/run-ledger.jsonl as local JSON. The RAG bucket name for textS3Uri is a runner parameter that EmbedMain (rag) supplies. Local backends assume one writer per root (lock file).
RISKS: Documents whose text or vector write fails after a paid response are re-embedded on resume (the run stops at that request). Tokens of a response rejected by Embedder.checkBatch are not ledgered, because spend-ledger-v1 requires 0 for failed requests; this happens at most once per run because the run stops. Text objects are not fsynced individually, so an OS crash (not a process crash) could lose recent ones. Real-data throughput is not measured in this step. Appending query-embedding lines to the run's ledger after the manifest breaks manifest/ledger agreement unless step 6 handles it.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 4 (rag-engineer): templates, VoyageEmbedder (stub-server tests only), EmbedMain --dry-run / --run --cap-tokens wiring the runner with LocalObjectBackend.store and LocalVectorBackend.store under target/embeddings/run=<graph hex>/, with this report and the Step 1 and Step 2 reports pasted in.
```

## Step 4: rag-engineer (templates, Voyage adapter, dry run, smoke tests)

Step 4 is done: the templates, the Voyage adapter, `EmbedMain`, the dry run on the real fact files and the retrieval smoke tests are in place. The full `sbt check` passed in this run (715 s). No Voyage request was made, the key variable was never read, and no AWS call was made.

**Correct the corpus total before you show the estimate.** The five per-index counts match the counts in ruling H1 exactly, but they add up to **313,813 documents**, not the 321,813 given in repair 01 and the step 1 and step 2 reports. That earlier total was an addition error of 8,000; no documents are missing.

**Dry run on the real fact files** (graph run `sc:run:e45b5aee…161dcb11`, fact-files manifest SHA-256 `8b8b145f…233ec`, model `voyage-4/1024/float`, embedding run ID `sc:run:55bf49bf…7f6414`). It wrote nothing: `target/embeddings` still does not exist.

| Index | Documents | Characters | Tokens, chars/3 (conservative) | Tokens, chars/4 (typical) | Requests | Minutes at the throttle (conservative, typical) | US dollars |
|---|---|---|---|---|---|---|---|
| researcher-profile-v1 | 163,717 | 189,118,717 | 63,094,139 | 47,341,061 | 1,280 | 31.55, 23.67 | 0 |
| collaboration-community-v1 | 38,304 | 24,767,928 | 8,269,548 | 6,206,421 | 300 | 4.13, 3.10 | 0 |
| paper-abstract-v1 | 111,765 | 35,700,376 | 11,937,343 | 8,967,059 | 874 | 5.97, 4.48 | 0 |
| collaboration-path-v1 | 20 | 23,915 | 7,978 | 5,989 | 1 | 0.00, 0.00 | 0 |
| topic-institution-summary-v1 | 7 | 979 | 328 | 248 | 1 | 0.00, 0.00 | 0 |
| **Total** | **313,813** | **249,611,915** | **83,309,336** | **62,520,778** | **2,456** | **41.65, 31.26** | **0** |

- **Cap:** the conservative total fits the 150M cap. Both figures are inside the 200M free tokens, so the expected cost is $0.
- **Duration:** the minutes are throttle time only; Voyage's response time is not included.
- **Number audit:** every one of the 313,813 texts was checked, and none has a number that is not in its fact row.
- **Identity:** 43,898 profiles say the identity is not fully resolved, which matches step 2.
- **Length:** the longest text is 1,989 characters. Four texts had lists cut to fit, and no field had to be shortened further.
- **Samples:** the log has one real rendered text per type, plus an unresolved-identity profile.

**Decisions for you before step 6**
1. **RAG bucket name.** Each vector's metadata records an S3 address for its text (`textS3Uri`), which includes the bucket name. No bucket is configured locally, so `--run` needs `--rag-bucket` or `SCHOLARCHAIN_RAG_BUCKET`. The dry run used the placeholder `scholarchain-rag-dryrun`. Vectors written with a placeholder would need that address rewritten at upload time, so please choose the real name before the paid run.
2. **Token cap.** The researcher texts are about 30% long hex IDs, which may count as more tokens than one per three characters. Even at one token per two characters, the whole corpus would be about 125M tokens, still under the 150M cap. If the cap is ever reached, the run stops cleanly and can be resumed.

**Three things that changed while I worked**
- The first real dry run refused to render a 6-hop path because its hop lines would not fit in 2,000 characters. I moved the researcher and edge IDs into lists that can be cut, kept each hop's numbers in its own line, and added a regression test.
- I added a read-only `--samples N` option to the dry run so you and the reviewer can read real texts before approving.
- Query embeddings in step 6 get their own spend ledger under `smoke-queries/`, so the embedding run's manifest and ledger stay equal.

**Known-answer smoke queries for step 6** (top 5; the expected IDs come from the fact files):

| ID | Query text | Index | Expected entity |
|---|---|---|---|
| r01 | Carlos López-Martínez | researcher-profile | `orcid:0000-0002-1366-9446` |
| r02 | Oscar Castillo | researcher-profile | `orcid:0000-0002-7385-5689` |
| r03 | Kun-Shan Chen | researcher-profile | `sc:researcher:sc-id-v1:b9a98f3e5d4a4c909dec332a56342b5ecd70ac614279449ddb755c2a88dac3d1` |
| r04 | Leif Azzopardi | researcher-profile | `orcid:0000-0002-6900-0557` |
| r05 | Eric Anterrieu | researcher-profile | `orcid:0009-0007-2233-9098` |
| p01 | Leaf chlorophyll content estimation from Sentinel-2 MSI data | paper-abstract | `doi:10.1109/igarss.2017.8127608` |
| p02 | QoS-distinguished achievable rate region for high speed railway wireless communications | paper-abstract | `doi:10.1109/wcnc.2015.7127782` |
| p03 | BDDC for higher-order discontinuous Galerkin discretizations | paper-abstract | `doi:10.1007/978-3-642-35275-1_66` |
| i01 | Goddard Space Flight Center | topic-institution-summary | `openalex:I1306266525` |
| i02 | Cambricon | topic-institution-summary | `openalex:I4401726770` |
| c01 | collaboration path between Yann Kerr and Adriano Camps | collaboration-path | `sc:path-evidence:10508f8c9a4ddd427a505a77e61b260c574ec59b8e4829c4c353c8ab14562e27` |
| c02 | how is Irena Hajnsek connected to Maarten de Rijke | collaboration-path | `sc:path-evidence:2c17c108c7b094b8b1408609404eb890138c217ee29c69276bd8a37d463a313a` |

There is no community query, because community texts carry no names (ruling H2).

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 4 (templates, Voyage adapter, dry run, smoke tests), with repair-01 rulings H1 and H2 and the Step 1, 2 and 3 reports
FILES CREATED: /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/semantic/TextSafety.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/semantic/SemanticTemplates.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/semantic/RenderAudit.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/semantic/FactFileDocuments.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/semantic/SemanticContext.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/embedding/VoyageEmbedder.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/embedding/EmbedMain.scala; /home/rezas/ScholarChain/modules/rag/src/main/scala/scholarchain/rag/embedding/KnownAnswerQueries.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/RagFixtures.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/SemanticTemplatesSuite.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/VoyageEmbedderSuite.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/FactFileDocumentsSuite.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/EmbedMainSuite.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/RetrievalSmokeSuite.scala; /home/rezas/ScholarChain/modules/rag/src/test/scala/scholarchain/rag/KnownAnswerQueriesSuite.scala; /home/rezas/ScholarChain/modules/rag/src/test/resources/smoke/known-answer-queries-v1.json
FILES MODIFIED: none
COMMANDS RUN: read-only inspection (grep, sed, find, ls; python3 -I read-only scans of the real fact files to choose known-answer queries); sbt -batch rag/compile (twice: first failed on the identifier `given`, fixed; then success); nohup sbt -batch rag/test, six runs (test1: fixture compile errors; test2: one ambiguous import; test3: 42/45, three test-data defects fixed; test4: 45/45; test6: 46/46 after adding --samples) plus testOnly SemanticTemplatesSuite (test5: 14/14); real-data dry run (nohup sbt rag/runMain EmbedMain --dry-run, with placeholder non-secret values for the three required model-ID variables and --rag-bucket scholarchain-rag-dryrun), three runs: run1 failed closed on collaboration-path.jsonl line 6 (6-hop path over 2,000 characters; template fixed and regression test added); run2 succeeded; run3 with --samples 1 succeeded (logs target/p08-step4-dry-run{,2,3}.log); nohup sbt -batch check > target/p08-step4-rag-check.log (PID 261335), five bounded waits (timeout 160 tail --pid), free -h at every wait
TEST RESULTS: sbt check [success] Total time: 715 s (0:11:55.0), completed Nov 18, 2026, 10:29:43 PM. Per-project totals: 115 (1 ignored), 46 (rag, new), 95, 333, 62, 183, 132, 119; 0 failed; 0 "==> X" lines in the log. rag suites: SemanticTemplatesSuite 14, VoyageEmbedderSuite 10, EmbedMainSuite 8, FactFileDocumentsSuite 6, RetrievalSmokeSuite 6, KnownAnswerQueriesSuite 2.
VALIDATION RESULTS: scalafmt check passed; verifyHadoopClasspath OK (no AWS SDK, hadoop-aws, or LLM client libraries); verifyPlatformPin OK (27 classpaths); markTestRun updated .claude/.last-test-run. Real dry run: 313,813 documents (163,717 / 38,304 / 111,765 / 20 / 7); 249,611,915 characters; 83,309,336 conservative and 62,520,778 typical tokens; 2,456 requests; 41.65 / 31.26 minutes at the throttle; $0 / $0; fits the 150M cap; number audit 0 of 313,813 texts with an unsupported number; 43,898 unresolved-identity profiles; longest text 1,989 characters; 4 texts with cut lists; no output written. Lowest memory during sbt check: 1.9Gi available + 6.5Gi free swap (above the 1 GiB floor). No new library; rag depends on core and storage only; no Voyage or AWS call; the key variable was never read.
ASSUMPTIONS: Template version semantic-templates-v1; texts are plain lines joined by newlines. Every fact string is cleaned of control, line-break and format characters, and every number is the exact fact value. Free-text fields are capped at 300, then 120, then 40 characters, and the harder caps are used only after every list is cut; a text that still does not fit is refused. sourceDataset is DBLP when it is among the row's sources, otherwise the first source. sourceRecordIds are the entity plus the venue and author records whose names are copied. Retrieval always adds the query embedder's model version to the filter. The semantic-context-v1 record also carries schemaVersion, index, vectorKey and textHash. Query embeddings use their own ledger with run ID EmbeddingRunId(graph run, SHA-256 of the query file, known-answer-queries-v1, model version). The Voyage request sends no truncation parameter, since texts are at most 2,000 characters. A model name echoed by the response must equal voyage-4. EmbedMain loads configuration from the process environment, which requires the three model-ID variables; the dry run used placeholder values.
RISKS: (1) The corpus total is 313,813, not 321,813 as repair 01 and the step 1 and step 2 reports state (an addition error; every per-index count matches). (2) The RAG bucket name goes into every vector's textS3Uri; the dry run used a placeholder, and step 6 needs the real name or a rewrite at upload in 8b. (3) Hex IDs (about 30% of researcher text) may tokenize denser than 3 characters per token; at 2 characters per token the corpus is about 125M tokens, still under the 150M cap, and the cap is enforced again after each response. (4) Community texts carry no researcher names (H2), so no community smoke query exists. (5) Minor wording: "Length: 1 hops."; a title ending in "." renders as ".".". (6) VoyageEmbedderSuite contains a fake test key literal (not a secret).
MANUAL ACTION REQUIRED: Before step 6, the human approves the dry-run estimate with an explicit token cap and decides the RAG bucket name (pass --rag-bucket or set SCHOLARCHAIN_RAG_BUCKET).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 5 (code-reviewer, one round, before any paid call), with the step 1 to 4 reports pasted in. Step 6 command: sbt "rag/runMain scholarchain.rag.embedding.EmbedMain --run --cap-tokens <approved cap> --graph-run-id sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11 --rag-bucket <name>", then "--smoke-queries modules/rag/src/test/resources/smoke/known-answer-queries-v1.json" with the same graph run, a cap and a bucket.
```

## Step 5: code-reviewer (one round, before any paid call)

The verbatim step 5 report is archived in `review-report.md` in this directory (verdict: APPROVE, minors m1 to m6, questions Q1 and Q2).

Orchestrator note: steps 1 to 5 are complete. Step 6 has not run, and no Voyage API call has been made. It waits for the human's explicit approval naming a token cap.

## Step 6: rag-engineer (the single paid embedding pass), run 1

Human approval received: --cap-tokens 140000000, --rag-bucket scholarchain-rag-uzair-2026.

I stopped step 6 before it started. `SCHOLARCHAIN_VOYAGE_API_KEY` is not set in my shell. Your rules say that if the variable is missing I must not look for it anywhere else, so this is BLOCKED-ON human.

I checked only whether the variable is set, using a parameter expansion that prints "set" or "unset" and never the value. It printed "key variable: unset". I did not read any key file or search other places for the key.

Nothing ran. No `EmbedMain --run`, no `--smoke-queries` and no Voyage request were made, so no tokens were used. `target/embeddings/` does not exist. I changed no code and deleted nothing.

**What I need from you:** start the session with the key exported in the shell that launches Claude Code. A subagent's shell gets its environment from the session, so the key has to be set before you start it. Then rerun step 6 in a fresh context with the same approval:
- `--cap-tokens 140000000`
- `--rag-bucket scholarchain-rag-uzair-2026`
- log to `target/p08-step6-run.log`, then smoke queries logged to `target/p08-step6-smoke.log`

**Two things to settle for the rerun:**
- **Model-ID variables:** `EmbedMain` loads config from the process environment and needs three model-ID variables. The step 4 dry run set non-secret placeholder values for them on its command line. The rerun will do the same unless they are already set in the session.
- **Where the step 6 report goes:** your approval says to append it to `agent-report.md`, but the orchestrator told me not to write that file, and the hook blocks subagents from writing under `docs/agent-runs/phase-*/`. So this final report is the step 6 report for the orchestrator to append.

```text
STATUS: BLOCKED-ON
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 6 (the single paid embedding pass), under the human approval naming --cap-tokens 140000000 and --rag-bucket scholarchain-rag-uzair-2026, with repair-01 and the Step 1 to 5 reports
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: a presence check that printed only set or unset (parameter expansion; the value was never printed) -> "key variable: unset"; free -h (5.5Gi available, 6.5Gi free swap); ls of target/ (target/embeddings does not exist); df -h of target (937G free)
TEST RESULTS: none (no run started; sbt check not run because step 6 changes no source)
VALIDATION RESULTS: Pre-flight failed: the API key variable is not set in the agent shell. 0 Voyage requests, 0 tokens used, 0 vectors stored, $0 charged. No embedding manifest, spend ledger or store exists for step 6.
ASSUMPTIONS: The subagent shell gets its environment from the Claude Code session, so the human must export the variable before starting the session. The step 6 rerun will pass the same non-secret placeholder model-ID variables as the step 4 dry run, unless the session already has them.
RISKS: none new. Review minors m1 to m4 and questions Q1 and Q2 still apply to the paid run.
MANUAL ACTION REQUIRED: The human exports SCHOLARCHAIN_VOYAGE_API_KEY in the shell that launches Claude Code (no agent reads or sets it). Then the orchestrator reruns step 6 in a fresh context with the same approval (cap 140000000, bucket scholarchain-rag-uzair-2026). The orchestrator archives this report; it is not written to agent-report.md by this agent (orchestrator instruction and hook boundary).
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: Pre-flight presence check printed "key variable: unset". The step 6 orders say: "If the variable is absent from your shell, do not look for it elsewhere: stop and return BLOCKED-ON human."
NEXT GATE: Human sets the key variable in the session environment; then step 6 is rerun (rag-engineer, fresh context) under the same approval.
```

## Step 6: rag-engineer (the single paid embedding pass), run 2 (rerun after the environment fix)

Human rerun instructions received: environment fixed; Q1 confirmed (tier 1); Q2 checked (API echoes "voyage-4"); approval unchanged (--cap-tokens 140000000, --rag-bucket scholarchain-rag-uzair-2026); placeholder model-ID variables accepted; report to confirm model version and absence of placeholders.

Step 6 finished. The single paid embedding pass completed without stopping: all 313,813 documents were embedded with 122,504,590 tokens, under the 140M cap and inside the free allowance, so $0 was charged. All 12 known-answer smoke queries returned the expected entity at rank 1. No code was changed and nothing was deleted.

**One thing to review first: the first launch was refused on configuration.** That launch stopped at config load with "Configuration 'scholarchain.application.environment' is missing (required). Set environment variable SCHOLARCHAIN_ENVIRONMENT". This happened before any embedder was built, so no request was sent, no tokens were used and no output root was created. I relaunched the same command with `SCHOLARCHAIN_ENVIRONMENT=PLACEHOLDER_ENVIRONMENT` added, which is the committed value in `config/local-placeholders.conf`. I treated this as a fresh start rather than a resume, because there was no saved state to resume from. I checked first that the embedding path and the RunLedger rows never read or carry this setting, and the placeholder scan below confirms it. If you count this as a restart that needed your approval, it is a deviation. The refused launch's log is kept at `target/p08-step6-run-launch1-config-refused.log`.

**Rerun confirmations**
- **Key presence:** the presence-only parameter-expansion check printed "key variable: set". The value was never printed. No key file was read, and the two step 6 logs contain no "Bearer", "Authorization" or "pa-" text.
- **Model version:** every written vector's `embeddingModelVersion` is `voyage-4/1024/float`, 313,813 of 313,813, checked across all five metadata files.
- **No placeholders:** `PLACEHOLDER` appears in 0 files under `target/embeddings/` and 0 times in both step 6 logs. That covers every vector's metadata, the text objects and their sidecars, the manifest, both spend ledgers, the RunLedger rows and the smoke results.

**Tokens: actual against the estimates**

| Index | Actual tokens (from usage) | Requests (including retries) |
|---|---|---|
| researcher-profile-v1 | 96,312,950 | 1,294 |
| collaboration-community-v1 | 13,718,401 | 301 |
| paper-abstract-v1 | 12,459,364 | 877 |
| collaboration-path-v1 | 13,532 | 1 |
| topic-institution-summary-v1 | 343 | 1 |
| **Total** | **122,504,590** | **2,474** |

- **Against the estimates:** actual use was 47% above the 83,309,336 conservative estimate and 96% above the 62,520,778 typical one. Researcher profiles came out at about 1.96 characters per token because of their long hex IDs, which the step 4 risk note anticipated.
- **Smoke queries:** 82 more tokens, in a separate ledger. Both ledgers together come to 122,504,672, under the 140,000,000 cap.
- **Free allowance:** about 77.5M of the 200M free tokens are left.

**Requests, 429s and retries**
- 2,474 requests were sent: the 2,456 the dry run planned, plus 18 retries.
- 18 transient failures, each recorded with 0 tokens, and each succeeded on its second attempt. There were no permanent failures, no failed documents and no model mismatch; the run accepted only responses echoing "voyage-4".
- I can't say how many of the 18 were 429s. The ledger and the log record only TRANSIENT_FAILURE, which covers 429, 5xx and timeouts alike.
- Time spent waiting on the throttle was 1,167,126 ms (19.5 minutes).

**Vectors per index against the dry run**

| Index | Dry run | Vectors stored | Rows in vectors.f32 |
|---|---|---|---|
| researcher-profile-v1 | 163,717 | 163,717 | 163,717 |
| collaboration-community-v1 | 38,304 | 38,304 | 38,304 |
| paper-abstract-v1 | 111,765 | 111,765 | 111,765 |
| collaboration-path-v1 | 20 | 20 | 20 |
| topic-institution-summary-v1 | 7 | 7 | 7 |
| **Total** | **313,813** | **313,813** | |

- **Text links:** all 313,813 `textS3Uri` values (bucket `scholarchain-rag-uzair-2026`) resolve to a file under `objects/rag/texts/...`.
- **Text hashes:** in a 1-in-50 sample of the text objects, every SHA-256 equals its vector's `textHash`.
- **Metadata size:** the longest metadata value is 209 characters, within the 256 limit.

**Manifest and RunLedger**
- **Manifest:** `/home/rezas/ScholarChain/target/embeddings/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/manifests/attempt=001/embedding-run-manifest.json`, SHA-256 `f236fb1613370e6c89b7f49466ee52ef06055fed96561c871d680be1055adfb8`.
  - It records status COMPLETED, 2,474 requests, 122,504,590 tokens, 18 retries, 18 failures, the 140,000,000 cap, estimated and actual dollars of 0, and a start and end of 05:11:19.690Z to 06:18:13.737Z.
  - It matches the spend ledger: 2,474 lines whose tokens sum to 122,504,590, with the last cumulative figure also 122,504,590 and cumulative dollars 0.
- **RunLedger** (`manifests/attempt=001/run-ledger.jsonl`), embedding run `sc:run:55bf49bf…7f6414`:
  - manifest row: RECORDED
  - embed step: SUCCEEDED, 313,813 items, 18 retries, 0 failed items
  - text load: 313,813 written, 0 conflicts
  - vector load: 313,813 written, 0 conflicts

**Size, time and memory**
- Store size on disk (`du -sh`): 4.0G in total, of which 2.5G is text objects (627,626 files, one object and one sidecar per text) and 1.5G is vectors. The spend ledger is 864K and the manifests 16K.
- Wall time: 66 min 54 s for the run (sbt total 4,017 s) and 13 s for the smoke queries.
- Lowest memory seen: 2.1Gi available with 8.0Gi swap free, at 00:16:26. The run never came near the 1 GiB floor.

**Smoke queries** (results file `.../smoke-queries/attempt=001/results.json`, SHA-256 `b94b03a4…62351`). Every expected entity was rank 1, with the top score shown and the second-best score for comparison:

| Query | Expected entity | Top score | Second score | Result |
|---|---|---|---|---|
| r01 Carlos López-Martínez | orcid:0000-0002-1366-9446 | 0.4970 | 0.4703 | pass |
| r02 Oscar Castillo | orcid:0000-0002-7385-5689 | 0.4683 | 0.4372 | pass |
| r03 Kun-Shan Chen | sc:researcher:…b9a98f3e…dac3d1 | 0.5083 | 0.4910 | pass |
| r04 Leif Azzopardi | orcid:0000-0002-6900-0557 | 0.4086 | 0.3670 | pass |
| r05 Eric Anterrieu | orcid:0009-0007-2233-9098 | 0.4367 | 0.3533 | pass |
| p01 Leaf chlorophyll content | doi:10.1109/igarss.2017.8127608 | 0.7688 | 0.7039 | pass |
| p02 QoS railway rate region | doi:10.1109/wcnc.2015.7127782 | 0.7793 | 0.6727 | pass |
| p03 BDDC discontinuous Galerkin | doi:10.1007/978-3-642-35275-1_66 | 0.7164 | 0.5973 | pass |
| i01 Goddard Space Flight Center | openalex:I1306266525 | 0.6132 | 0.2337 | pass |
| i02 Cambricon | openalex:I4401726770 | 0.3710 | 0.1632 | pass |
| c01 path Kerr and Camps | sc:path-evidence:10508f8c…e27 | 0.6957 | 0.5390 | pass |
| c02 Hajnsek to de Rijke | sc:path-evidence:2c17c108…13a | 0.4869 | 0.3543 | pass |

The full top 5 for each query, with IDs and scores, is in `target/p08-step6-smoke.log` and in `results.json`. The researcher-name margins are narrow, between 0.017 and 0.08, which is worth noting for the retrieval evaluation in Phase 16.

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: docs/agent-runs/phase-08/prompt.md, Step 6 (the single paid embedding pass), rerun after run 1 BLOCKED-ON human; human approval (--cap-tokens 140000000, --rag-bucket scholarchain-rag-uzair-2026) and human rerun instructions; repair-01; Step 1 to 5 reports
FILES CREATED: Output under /home/rezas/ScholarChain/target/embeddings/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/ (objects/, vectors/ with 5 indexes, spend-ledger.jsonl, manifests/attempt=001/{embedding-run-manifest.json, run-ledger.jsonl}, smoke-queries/{spend-ledger.jsonl, attempt=001/results.json}); logs /home/rezas/ScholarChain/target/p08-step6-run.log, /home/rezas/ScholarChain/target/p08-step6-smoke.log, /home/rezas/ScholarChain/target/p08-step6-run-launch1-config-refused.log (the refused first launch's log, renamed with mv); /home/rezas/ScholarChain/target/p08-step6-run.start (a 26-byte timestamp written by shell redirection under target/; disclosed, not needed)
FILES MODIFIED: none (no source, config, prompt or schema changes; nothing deleted)
COMMANDS RUN: presence-only parameter-expansion check -> "key variable: set"; launch 1: nohup sbt -batch "rag/runMain ...EmbedMain --run --cap-tokens 140000000 --graph-run-id sc:run:e45b5aee...161dcb11 --rag-bucket scholarchain-rag-uzair-2026" with placeholder model-ID variables (PID 3177) -> refused at config load (SCHOLARCHAIN_ENVIRONMENT missing), 0 requests; one grep blocked by guard-dangerous.sh as secret material (over-block on the pattern text "application.env"; I used the Read tool on config/scholarchain.conf and config/local-placeholders.conf instead, as the guard rule allows); launch 2: same command plus SCHOLARCHAIN_ENVIRONMENT=PLACEHOLDER_ENVIRONMENT (PID 4404), 21 bounded waits (timeout 160 tail --pid; two returned early because I issued them in parallel, after which they ran one at a time), free -h at each wait; smoke: nohup sbt -batch "rag/runMain ...EmbedMain --smoke-queries modules/rag/src/test/resources/smoke/known-answer-queries-v1.json --graph-run-id <same> --cap-tokens 140000000 --rag-bucket scholarchain-rag-uzair-2026" (PID 24342), 1 bounded wait; read-only checks: sha256sum, du -sh, ls, python3 -I scans of metadata, ledgers and objects, grep for PLACEHOLDER and key markers; git status (modules/rag unchanged since step 4)
TEST RESULTS: sbt check not run (step 6 changed no source; the last sbt check passed in step 4, 715 s). Paid run: [success] Total time: 4017 s, status COMPLETED. Smoke: [success] Total time: 13 s, "known-answer queries: 12 of 12 found in the top 5", all at rank 1.
VALIDATION RESULTS: 122,504,590 tokens (usage) over 2,474 requests (2,456 + 18 retries); 18 transient failures, all retried and successful; 0 permanent failures; 0 failed documents; estimates were 83,309,336 conservative and 62,520,778 typical. Vectors 313,813 = dry run (163,717 / 38,304 / 111,765 / 20 / 7); every embeddingModelVersion is voyage-4/1024/float; 0 placeholder occurrences in any output or log; 0 unresolved textS3Uri; 0 hash mismatches in the sample; longest metadata value 209 characters. Manifest SHA-256 f236fb1613370e6c89b7f49466ee52ef06055fed96561c871d680be1055adfb8 matches the ledger (2,474 lines, 122,504,590 tokens) and the RunLedger rows (embed SUCCEEDED, 313,813 items, 18 retries; loads 313,813 written, 0 conflicts). Smoke ledger 82 tokens; both ledgers 122,504,672, under the 140,000,000 cap; $0 charged (inside the 200M free allowance). Store 4.0G (objects 2.5G, vectors 1.5G). Wall time 66 min 54 s. Lowest memory 2.1Gi available, 8.0Gi swap free.
ASSUMPTIONS: A launch refused at config load, with no state created, is a fresh start, not a resume. SCHOLARCHAIN_ENVIRONMENT=PLACEHOLDER_ENVIRONMENT (the committed placeholder) is acceptable because no embedding output reads it; the output scan found 0 placeholders. Dollars follow EmbeddingCost on this run's tokens only; 3 + 22-token earlier key tests are outside it.
RISKS: (1) Tokenization was 47% above the conservative estimate (researcher profiles about 1.96 characters per token); about 77.5M free Voyage tokens remain for any future embedding. (2) The 18 transient failures are not classified by cause, because the ledger stores no HTTP status, so the 429 count is unknown. (3) Researcher-name smoke margins are narrow (0.017 to 0.08). (4) The refused first launch and relaunch need your acceptance (see the top of the report). (5) Review minors m1 to m6 still apply; m1 did not occur (one bucket throughout), and m4 did not occur (no cap stop). (6) Step 3's caveat applies: text objects are not fsynced individually.
MANUAL ACTION REQUIRED: The human reviews this step 6 report at the gate, including the relaunch disclosure. The orchestrator appends this report to docs/agent-runs/phase-08/agent-report.md (subagent writes there are blocked by hook).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 8 (step 6 results, acceptance criteria 4 to 6 and 8); then the human commit.
```
