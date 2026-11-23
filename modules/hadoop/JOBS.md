# ScholarChain Hadoop MapReduce job contracts

Owner: `hadoop-engineer`. Module: `modules/hadoop` (sbt project `hadoop`, depends on `core` and
`entityResolution` only). Package root: `scholarchain.hadoop`.

Every job is a real Hadoop MapReduce job (InputFormat, Mapper, optional Combiner, Partitioner,
Reducer, OutputFormat) submitted through `org.apache.hadoop.mapreduce.Job`. Locally it runs on
Hadoop's local job runner (`mapreduce.framework.name=local`, `fs.defaultFS=file:///`). No job reads
or writes S3 in Phase 4.

## 1. Common rules (all jobs)

| Topic | Rule |
|---|---|
| Records | JSON Lines, one record per line, no key. Every primary output is a `core` wire record encoded with `scholarchain.core.wire.Wire.encode` (validated before writing). Records read back from earlier jobs are decoded with `Wire.decode` (validated again); a failure is a `CONTRACT_VALIDATION_FAILED` reject and a `SCHEMA_FAILURE_RECORDS` count. |
| Provenance | Every derived record carries `Provenance(sources, runId, policyVersion = entityResolution.policyVersion, schemaVersion)`. Mention-level records (author-paper, team, pair) list exactly one source: the work source record whose `(dataset, sourceRecordId)` generated the mention IDs. MatchCandidate (`match-candidate-v4`) lists the source records of both endpoints and carries the feature set version in its own `featureSetVersion` field (`MatchFeatures.FeatureSetVersion`, `mf-v2`), so the meaning of its feature map is in the record itself; its provenance `modelVersion` and `promptVersion` are None (no model shapes a candidate). Topics, institutions, and venues read from many records list the one record their kept copy was read from. |
| Rejects | Versioned output `rejects/reject-v1/` in every job: `core` `RejectRecord` (`reject-v1`): stage ID, source dataset, source record key and/or input file and byte offset, reason code, detail (at most `RejectRecord.MaxDetailLength` = 512 UTF-16 chars), excerpt (at most `RejectRecord.MaxExcerptLength` = 256 UTF-16 chars), SHA-256 of the raw record, run ID, snapshot. Excerpt and `rawHash` (`RawText`) come only from raw source record text: the DBLP XML record as decoded, a source JSON line, or an ORCID file. They are never taken from derived JSON, which carries the run ID, so the same input gives the same `rawHash` on every attempt. Duplicate-record rejects made in a reducer get their own raw record's `RawText`, carried through the shuffle (J01, J02) or read from J01's `raw-refs/raw-ref-v2` (J07). A DBLP record over `pipeline.dblp.maxRecordBytes` keeps only its first bytes, so its excerpt comes from them, but its `rawHash` is the hash of the complete record, streamed by the reader over every byte (`StreamingTextHash`), never a prefix hash. Rejects of hadoop-internal data (an unreadable intermediate line, a key or group of J03 to J06, a work line J07 cannot build a team from) have no raw source text and carry neither field; their input file and offset locate the line. A J01 venue reject carries the venue name as its excerpt, with no hash. Detail and excerpt are cut by `Rejects.fitChars`: the longest prefix within the limit that ends on an extended grapheme cluster boundary (JDK `\X`), so a surrogate pair or a letter and its combining marks are never split (a single cluster longer than the limit is cut on a code point boundary). A reject that still fails validation is written without its excerpt, with the validation errors as detail (`REJECTS_FALLBACK_ENCODED`). Nothing is dropped silently: every record either reaches an output or a reject, or is counted in a named counter (for example records without an exact identifier). No job stops on one bad input record: unreadable hadoop-internal data (a blocking key `BlockingKey.parse` cannot read back, a group `BlockSplitter.plan` refuses, an unreadable intermediate line) becomes a `CONTRACT_VALIDATION_FAILED` reject (`InternalRejects`), naming the entity's source record when it can be read, else dataset DBLP and snapshot `run`. A source record nested deeper than `NestingLimits.MaxDepth` (256 levels: XML elements of a DBLP record or an ORCID file, JSON arrays and objects of a source line) is a `MALFORMED_XML` or `MALFORMED_JSON` reject ("nesting depth exceeds the limit"), checked before any recursive code runs, so a pathological record never stops a task with a `StackOverflowError`. |
| Output layout | `<pipeline.local.outputRoot>/snapshot=dblp-<dblp snapshot>/run=<64 hex of the run ID>/<stage id>/<output>/<schema version>/part-{m,r}-NNNNN.<codec>`, plus `_SUCCESS` and `_counters.json` per job, and `run-manifest.json` (`core` RunManifest) and `run-outputs.json` (run output manifest, below) per run. |
| Run ID | `core` `RunId.of(RunInputs, attempt)`: pipeline name, code version label (`--code-version`, free text), configuration hash, every input snapshot (keyed by input type and path relative to `pipeline.local.inputRoot`), policy versions (`entityResolution`, `matchFeatures` = `MatchFeatures.FeatureSetVersion`, `mf-v2`, `hadoopPipeline` = `hadoop-pipeline-v1`), parameters (the DTD path and SHA-256, `dblp.maxRecordBytes`, and `code.sha256`), and the attempt number. `code.sha256` is `CodeDigest.of()`: the SHA-256 over every file of the compiled `core`, `entityResolution`, and `hadoop` code locations (class directories or jars, each file by relative path and content), so the run ID never relies on the free-text label alone (ruling 10). The configuration hash covers `configVersion`, `entityResolution.policyVersion`, every `entityResolution.blocking.*` value, and every `pipeline.*` value (including `pipeline.dblp.maxRecordBytes` and `pipeline.local.maxTasks`) except the local input and output roots (locations, not content). |
| No reuse (ruling 10) | Output paths are a function of the run ID. The pipeline never reports or reuses output of a job it did not run in the current invocation: `Pipeline.writeManifest` refuses an existing run root, `Pipeline.run` refuses a run root holding any stage directory or `run-outputs.json`, and `JobSupport.run` refuses any existing job output directory, complete (`_SUCCESS`) or not. Existing output is never overwritten or deleted; rerun with a new `--attempt` (a new run ID and path). |
| Run output manifest | `run-outputs.json` (hadoop-internal `run-outputs-v1`), written by `Pipeline.run` after the last job: the run ID and, per job in run order, its stage, its `scholarchain` and `scholarchain.detail` counters, and per output `{output, partitions, records, sha256}` (the `OutputDigest` content digest computed right after the job ran). It holds no path, time, or host, so two runs of the same code on the same inputs write byte-identical files. The run report prints its SHA-256 and takes every output digest from it; it refuses to report if the run root holds an output no job of this invocation digested. |
| Partitioning | Explicit `StableKeyPartitioner` (FNV-1a 32-bit of the UTF-8 map output key, unsigned, mod reducers), except J07 (`WorkIdPartitioner`, FNV-1a of the work ID field, with `WorkIdGroupingComparator` for a secondary sort) and J08 (`PairGroupPartitioner` and `PairGroupingComparator`: the work ID field, plus the block field of a chunked team, D69). |
| Reducers | `pipeline.reducers.forJob(<job name>)`: `pipeline.reducers.default` (4) unless `pipeline.reducers.overrides` names the job. Job names: `dblp-extract`, `source-normalize`, `exact-index`, `exact-join`, `blocking`, `candidates`, `teams`, `pairs`, `export`; any other override name fails the run at start. |
| Compression | `pipeline.intermediateCompressionCodec` (default `snappy`; `deflate`, `gzip`, `bzip2` allowed) for map output (`mapreduce.map.output.compress`) and for every job output (inter-job and final). |
| Determinism | No mutable state is shared between tasks (all task state is created in `setup`). Speculative execution is off. Every reducer orders its group values before writing (or receives them sorted by a secondary sort). Keys and features come from pure `entityResolution` functions. Output records do not depend on split sizes, map task counts, or reducer counts (tested). |
| Counters | Group `scholarchain`, registered with value 0 by every task: `INPUT_RECORDS`, `ACCEPTED_RECORDS`, `REJECTED_RECORDS`, `DUPLICATE_RECORDS`, `CONFLICT_RECORDS`, `OVERSIZE_BLOCKS`, `OVERSIZE_AUTHOR_TEAMS`, `EMITTED_PAIRS`, `MISSING_KEY_RECORDS`, `SCHEMA_FAILURE_RECORDS`. Group `scholarchain.detail` holds job-specific counters, including `REJECT_<reason>` for each reject. |
| Entity-resolution calls | Blocking keys: `BlockingKeys.work`, `BlockingKeys.researcher`; bounded blocks: `BlockSplitter.plan`, `BlockSplitter.tooLargeToSplit`, `BlockSplitter.tooLargeMarker`, `BlockSplitter.candidatePairs`; features: `MatchFeatures.work`, `MatchFeatures.researcher`; names and titles: `Names.normalizedName`, `Titles.normalize`, `Titles.normalizeVenue`, `Titles.stripMarkup`; identifiers: `Identifiers.doi`, `Identifiers.arxiv`, `Identifiers.orcid`, `Identifiers.openAlexWork` (plus `core` `WorkId`, `MentionId`, `Orcid`, `SourceAuthorProfileId`, `WorkTextId`, `TextHash`). Nothing in this module reimplements them (`KeysAndPartitionsSuite` checks it). OpenAlex topic, field, source, and institution IDs (`openalex:<rest>`, `NormSupport.openAlexEntity`) have no parser in `core` or `entityResolution`. |

## 2. Job graph

```text
DBLP XML (gz prefix) --J01--> works, venues, raw refs ---------+--> J07 --> author-papers, teams --> J08 --> pairs
                                                               |
OpenAlex, Crossref JSONL, ORCID XML --J02--> works, profiles,  |
                         topics, institutions, work-texts -----+--> J03 --> exact index --> J04 --> exact MatchCandidates
                                                               |
                                                               +--> J05 --> bounded blocks --> J06 --> blocked MatchCandidates

J01 + J02 + J07 + J08 outputs --J09--> Spark-ready partitioned files
```

Run order: J01, J02, J03, J04, J05, J06, J07, J08, J09 (J03 to J06 and J07 to J08 are independent
chains; the local driver runs them in sequence).

## 3. Job contracts

### J01 DblpExtractJob (`J01-dblp-extract`)

| Item | Contract |
|---|---|
| Input format | `DblpXmlInputFormat`, read by `DblpRecordReader` with the XML-aware `DblpScanner`. Lexical rules: comments, CDATA sections, processing instructions, and markup declarations (the DOCTYPE with its internal subset, including quoted literals, comments, and PIs inside it) are skipped whole, so text in them never starts or ends a record; a record starts at `<type` (`type` from the `<dblp>` content model of the DTD: article, inproceedings, proceedings, book, incollection, phdthesis, mastersthesis, www, person, data) followed by whitespace, `>`, or `/`; its start tag ends at the first `>` outside quoted attribute values and is self-closing (one complete record) when the last byte before that `>` is `/`, whatever attributes precede it; a `<` ends any tag as broken, also inside a quoted attribute value (XML 1.0 forbids it there), so an unclosed quote never swallows the records after it (the broken record is read to its end tag and fails parsing); the record ends at `</type`, optional whitespace, `>`. An element outside records that is neither a record type nor the `dblp` root (and is not nested in another such element), for example a misspelt `<articel>`, is skipped and counted in the detail counter `UNKNOWN_TOP_LEVEL_ELEMENTS`, never dropped silently. Top-level names never nest in records (DTD), so a top-level start tag inside a record ends that record as `truncated` (unterminated) and starts the next one, instead of swallowing it. Splits: uncompressed files are cut at byte boundaries, then `DblpSplitPlanner` scans each multi-split file once in the driver with the same scanner and moves every boundary forward to the first record start at or after it, so every split starts outside any markup; a record belongs to the split where it starts, and a reader stops at the first record start at or after its split end and reads past the end to finish its last record. No record is split across mappers, and J01 reads the same records (bytes and offsets) at every split size (tested at every split size on fixtures, and J01 digests at three split sizes plus the whole file). Gzip input (detected by magic bytes, so the `.gz.prefix-16777216` file qualifies) is not splittable; a gzip stream that ends early ends the input. A record whose closing tag never arrives is returned flagged `truncated`. A record over `pipeline.dblp.maxRecordBytes` (configuration, PROVISIONAL default 16 MiB; ruling 7) is flagged `tooLarge` and not buffered beyond that; the bytes past the limit are streamed into its full-record hash. A pipeline job configuration or task without `scholarchain.pipeline.dblp.maxRecordBytes` fails (no fallback). |
| Input key, value | `LongWritable` byte offset of the record (in the decompressed stream for gzip); `DblpRecordWritable` (offset, input file name, declared encoding from the XML declaration, record type, truncated, unterminated, tooLarge, size, raw bytes). |
| Mapper | Decodes bytes strictly in the declared encoding (ISO-8859-1 for DBLP); replaces entity references declared in the committed DTD (`datasets/samples/dblp/dblp.dtd`, parsed once per task with the JDK parser's declaration handler) with numeric character references; parses the record with a SAX parser that refuses DOCTYPEs and external entities; builds a `core` WorkRecord (`work-v2`): work ID by `WorkId.authoritative(DOI from a doi.org ee, arXiv ID from an arxiv.org/abs ee, DBLP key)`; title is the full text content with markup dropped and whitespace (including line breaks) collapsed; authors in document order, each a mention `MentionId.of(DBLP, key, position)` with raw name, `Names.normalizedName`, and the `orcid` attribute when its check character is valid; venue ID `dblp-venue:<key without last segment>` when the record names a journal or booktitle. |
| Mapper output | `W\t<dblp key>` -> `<input file>\t<offset>\t<work id>\t<RawText.encode>\t<WorkRecord JSON>`, where `RawText.encode` is `<TextHash of the raw XML record>,<Base64 of its UTF-8 excerpt>`; `V\t<venue id>` -> `1\t<dblp key>\t<venue name>`. Rejects are written by the mapper. |
| Combiner | `DblpExtractCombiner`: for `V` keys, one value per venue name with the summed count and smallest key; `W` values pass through. |
| Partitioner | `StableKeyPartitioner` on the full key. |
| Reducer input, output | Per DBLP key: the first record by (input file, offset) goes to `works/work-v2`, and its raw-ref line `<work id>\t<dblp key>\t<RawText.encode>\t<A or N>` goes to `raw-refs/raw-ref-v2` (hadoop-internal; read by J07; the last field is J07's author class, `A` when the work has authors). Later copies are `DUPLICATE_RECORD` rejects, each with the excerpt and `rawHash` of its own raw XML record. Per venue ID: one `core` Venue (`venue-v2`) named by its most frequent name (ties: smallest name) to `venues/venue-v2`. |
| Counters | Required set; detail: `RECORD_TYPE_<type>`, `TRUNCATED_RECORDS`, `INVALID_MENTION_ORCID_DROPPED`, `VENUE_NAME_VARIANTS`, `REJECT_<reason>`. |
| Reject conditions | `MALFORMED_XML` (truncated or unterminated record; parse error, including an entity not declared in the DTD), `RECORD_TOO_LARGE`, `UNSUPPORTED_RECORD_TYPE` (type not in `pipeline.dblp.recordTypes`), `ENCODING_ERROR`, `MISSING_REQUIRED_FIELD` (no key, no title), `INVALID_YEAR` (not four digits), `INVALID_IDENTIFIER` (every DOI or arXiv ee malformed), `NO_AUTHORITATIVE_WORK_ID`, `CONTRACT_VALIDATION_FAILED` (for example a title that normalizes to nothing), `DUPLICATE_RECORD`. |
| Reducers | `pipeline.reducers.forJob("dblp-extract")`. |
| S3 prefixes (Phase 12 template) | In: `s3://{raw_bucket}/raw/dblp/snapshot_date=<snapshot>/`. Out: `s3://{curated_bucket}/hadoop/snapshot=dblp-<snapshot>/run=<hex>/J01-dblp-extract/`. |
| Test fixture | `src/test/resources/fixtures/dblp/mini.xml` (entities, multiline title with markup, repeated authors, invalid ORCID, www, proceedings, no authors, bad year, no title, undeclared entity, duplicate key, truncated final record), `fixtures/dblp/unicode-utf8.xml`, `fixtures/dblp/lexical.xml` (records inside a comment, a PI, CDATA, and the DOCTYPE subset; a self-closing record with attributes; `>` and `/>` in an attribute value; spaced end tags; an unclosed record), and the committed `datasets/samples/dblp/dblp-2026-11-01-sample.xml`; suites `DblpReaderSuite`, `DblpExtractSuite`, `JobsIntegrationSuite`. |

### J02 SourceNormalizeJob (`J02-source-normalize`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat` over tagged inputs: `openalex-works`, `openalex-authors`, `crossref-works` (LINES: JSON Lines, one record per line; a line is never split) and `orcid` (WHOLE_FILE: one ORCID record summary XML per file, `*.xml` only; never split). Each input carries its dataset and snapshot. |
| Input key, value | `LongWritable` line offset (0 for whole files); `Text` line or file bytes. |
| Mapper | One normalizer per dataset (pure functions in `SourceNormalizers.scala`); an exception from a normalizer becomes a `CONTRACT_VALIDATION_FAILED` reject (`NORMALIZER_EXCEPTIONS`), never a job failure. OpenAlex work -> WorkRecord (work ID DOI else `openalex:W...`; source record ID `W<digits>` from `Identifiers.openAlexWork`, a non-work ID is `INVALID_IDENTIFIER`; mention ORCID iDs from `Identifiers.orcid`; authorships in order with raw name, OpenAlex author ID verbatim, valid ORCID, raw affiliations; topic IDs; venue `openalex:S...`), WorkText for `abstract_inverted_index`, Topic records for topic, subfield, field, and domain (with parent links), Institution records. OpenAlex author -> SourceAuthorProfile (variants, affiliations with first and last year, external IDs) and Institutions. Crossref work -> WorkRecord (DOI work ID; authors from given and family or organization name; ORCID; affiliations) and WorkText for a JATS abstract (markup stripped). ORCID record -> SourceAuthorProfile (given, family, credit names; other names; external identifiers; employments and educations with department, role, years, and ROR as `ror:<id>`). WorkText records are written with `reuseAllowed = false` and a basis citing `datasets/dataset-manifest.yaml`; WorkRecord `abstractTextRef` holds the work text ID. |
| Mapper output | `W\t<dataset>\t<source record id>`, `P\t<profile id>`, `T\t<topic id>`, `I\t<institution id>`, `X\t<work text id>` -> `<input file>\t<offset>\t<RawText.encode of the raw source record (line or file)>\t<record JSON>`. |
| Combiner | None. |
| Partitioner | `StableKeyPartitioner`. |
| Reducer input, output | Works, profiles, work texts: first copy by (input file, offset) kept; later copies are `DUPLICATE_RECORD` rejects, each with the excerpt and `rawHash` of the raw source record it was read from. Topics, institutions: one record per ID (smallest by content); differing content for one ID counts `CONFLICT_RECORDS`. Outputs `works/work-v2`, `profiles/source-author-profile-v1`, `topics/topic-v2`, `institutions/institution-v2`, `work-texts/work-text-v1`. |
| Counters | Required set; detail `INPUT_<tag>`, `ENTITY_REPEATS_MERGED`, `INVALID_MENTION_ORCID_DROPPED`, `BLANK_LINES_SKIPPED`, `NORMALIZER_EXCEPTIONS`, `REJECT_<reason>`. |
| Reject conditions | `MALFORMED_JSON`, `MALFORMED_XML`, `UNSUPPORTED_RECORD_TYPE` (ORCID error document such as a locked record; non-record root), `MISSING_REQUIRED_FIELD` (no ID, title, DOI, or author name), `INVALID_IDENTIFIER`, `NO_AUTHORITATIVE_WORK_ID`, `CONTRACT_VALIDATION_FAILED` (including a normalizer exception), `DUPLICATE_RECORD`. |
| Reducers | `forJob("source-normalize")`. |
| S3 prefixes | In: `s3://{raw_bucket}/raw/openalex/snapshot_date=<snapshot>/`, `s3://{raw_bucket}/raw/orcid/snapshot_date=<snapshot>/`, `s3://{raw_bucket}/raw/crossref/retrieval_date=<date>/`. Out: `.../run=<hex>/J02-source-normalize/`. |
| Test fixture | `fixtures/sources/*.jsonl`, `fixtures/sources/orcid/*.xml`, plus the committed samples under `datasets/samples/`; suite `SourceNormalizersSuite`. |

### J03 ExactIdentifierIndexJob (`J03-exact-index`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `works` (J01 and J02 works), `profiles` (J02). |
| Input key, value | Line offset; record JSON. |
| Mapper | Decodes and validates the record; builds entities (work as SOURCE_RECORD `<DATASET>:<source id>`, each author mention as MENTION, profile as SOURCE_AUTHOR_PROFILE); emits one pair per exact-identifier key from `BlockingKeys` (`WD` DOI, `WA` arXiv, `WO` OpenAlex work; `RO` ORCID, `RX` OpenAlex author). A rendered key that `BlockingKey.parse` cannot read back is not emitted: it is a reject naming the entity's source record (`UNPARSEABLE_BLOCKING_KEYS`), and the entity's other keys are still emitted. |
| Mapper output | `<rendered exact key>` (for example `er-v1/WD/doi:10.1109/...`) -> entity JSON (hadoop-internal). |
| Combiner | None. |
| Partitioner | `StableKeyPartitioner`. |
| Reducer input, output | Per key: entities deduplicated by ID, sorted; groups of two or more go to `index/exact-index-v1` (hadoop-internal `{key, entries}`). A group larger than `maxSplitInputSize` is not buffered past that size and becomes an oversize marker (`oversize-blocks/oversize-block-v1`). A key that `BlockingKey.parse` cannot read is one reject for the group (`UNREADABLE_KEY_GROUPS`, `UNREADABLE_KEY_GROUP_MEMBERS`), never a job failure. |
| Counters | Required set (`MISSING_KEY_RECORDS`: works and profiles without any exact identifier; `DUPLICATE_RECORDS`: repeated entities, and records of one dataset sharing a work identifier); detail `MENTIONS_WITH_EXACT_ID`, `MENTIONS_WITHOUT_EXACT_ID`, `SINGLETON_KEYS`, `INVALID_IDENTIFIERS_SKIPPED`, `UNPARSEABLE_BLOCKING_KEYS`, `UNREADABLE_KEY_GROUPS`, `UNREADABLE_KEY_GROUP_MEMBERS`. |
| Reject conditions | `CONTRACT_VALIDATION_FAILED` on decode, for an unreadable exact key (mapper), and for an unreadable key group (reducer). |
| Reducers | `forJob("exact-index")`. |
| S3 prefixes | In: J01 and J02 outputs. Out: `.../run=<hex>/J03-exact-index/`. |
| Test fixture | Pipeline on committed samples (`PipelineSuite`); key derivation in `KeysAndPartitionsSuite`. |

### J04 ExactIdentifierJoinJob (`J04-exact-join`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `index` (J03). |
| Input key, value | Line offset; one exact-index group. |
| Mapper | Plans the group with `BlockSplitter.plan` (exact keys have no fallbacks, so a group over `maxBlockSize` becomes an oversize marker instead of a quadratic expansion); for every `BlockSplitter.candidatePairs` pair builds a `core` MatchCandidate (`match-candidate-v4`) with `MatchFeatures` features: WORK candidates (`sourceKind` SOURCE_RECORD, `targetKind` WORK = the other record's work ID) and RESEARCHER candidates (MENTION/SOURCE_AUTHOR_PROFILE endpoints in canonical order). Features whose input is missing are absent from the map, never 0.0 (`MatchFeatures` absent-versus-zero contract). Score = the primary similarity feature (`title_jaro_winkler` for works, `name_jaro_winkler` for researchers) read from the `MatchFeatures` result, clamped to [0, 1]: a blocking similarity, not a decision. When that feature is absent the score is None (`null` on the wire), never 0.0, so a missing score is not mistaken for a measured zero. `featureSetVersion` = `MatchFeatures.FeatureSetVersion` (`mf-v2`); provenance `modelVersion` None. An unreadable index line, a key `BlockingKey.parse` cannot read back, or a group `BlockSplitter.plan` refuses is a reject with the input file and offset (`SCHEMA_FAILURE_RECORDS`, `UNREADABLE_INTERNAL_RECORDS`), never a job failure. |
| Mapper output | `<idA>\t<idB>` -> `<blocking key>\t<candidate JSON>`. |
| Combiner | `PairDedupCombiner`: keeps the value with the smallest blocking key. |
| Partitioner | `StableKeyPartitioner`. |
| Reducer input, output | One candidate per pair (smallest blocking key) to `candidates/match-candidate-v4`; `CONFLICT_RECORDS` when the features show an identifier conflict (`id_any_conflict`). |
| Counters | Required set (`EMITTED_PAIRS` = candidates written, `OVERSIZE_BLOCKS`); detail `PAIR_FOUND_IN_SEVERAL_BLOCKS`, `CANDIDATE_VALIDATION_FAILED`, `UNREADABLE_INTERNAL_RECORDS`. |
| Reject conditions | `CONTRACT_VALIDATION_FAILED` for a candidate that fails `core` validation, and for an unreadable index line, key, or plan. |
| Reducers | `forJob("exact-join")`. |
| S3 prefixes | Out: `.../run=<hex>/J04-exact-join/`. |
| Test fixture | `PipelineSuite` (DBLP, OpenAlex, and Crossref samples share DOIs); `KeysAndPartitionsSuite`. |

### J05 BlockingKeyJob (`J05-blocking`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `works` (J01, J02), `profiles` (J02). |
| Input key, value | Line offset; record JSON. |
| Mapper | Every work, mention, and profile gets its primary key and refinement segments from `BlockingKeys` (researcher `RN` name key with `RC` coauthor and `RA` affiliation segments, using every coauthor on the work; work `WT` title-prefix/year key with `WF` full-title and `WV` venue segments). An entity without a primary key is listed in `unblocked/unblocked-v1` and counted `MISSING_KEY_RECORDS`; a primary key that `BlockingKey.parse` cannot read back is a reject naming the entity's source record (`UNPARSEABLE_BLOCKING_KEYS`). Mentions on works with more than `giantTeamThreshold` authors carry no coauthor names into feature inputs, so both coauthor features (`coauthor_jaccard`, `shared_coauthor_count`) are absent from their candidates' feature maps, not 0.0; the same holds for any endpoint without coauthors, such as a source author profile. |
| Mapper output | `<rendered primary key>` -> entity JSON with refinements. |
| Combiner | None (every member is needed for planning). |
| Partitioner | `StableKeyPartitioner`. |
| Reducer input, output | Buffers at most `maxSplitInputSize` members (larger groups become `TOO_LARGE_TO_SPLIT` markers without buffering); deduplicates by ID; `BlockSplitter.plan` splits a group over `maxBlockSize` by the configured fallback order into child blocks, and a child still oversize after every fallback becomes a `FALLBACKS_EXHAUSTED` marker. Bounded blocks of two or more members go to `blocks/block-v1`; markers to `oversize-blocks/oversize-block-v1`; group sizes to `block-groups/block-group-v1` (all hadoop-internal). A key `BlockingKey.parse` cannot read, or a group the plan refuses, is one reject for the group, never a job failure. |
| Counters | Required set (`ACCEPTED_RECORDS` = blocks written, `OVERSIZE_BLOCKS`); detail `BLOCK_SPLITS`, `OVERSIZE_MEMBER_SLOTS`, `SINGLETON_BLOCKS`, `UNPARSEABLE_BLOCKING_KEYS`, `UNREADABLE_KEY_GROUPS`, `UNREADABLE_KEY_GROUP_MEMBERS`. |
| Reject conditions | `CONTRACT_VALIDATION_FAILED` on decode, for an unreadable primary key (mapper), and for an unreadable or unplannable key group (reducer). |
| Reducers | `forJob("blocking")`. |
| S3 prefixes | Out: `.../run=<hex>/J05-blocking/`. |
| Test fixture | `PipelineSuite`; `KeysAndPartitionsSuite`. |

### J06 CandidateJoinJob (`J06-candidates`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `blocks` (J05). |
| Input key, value | Line offset; one bounded block. |
| Mapper | As J04 (features, provenance, and rejects), per bounded block (at most `maxBlockSize` members, so at most `maxBlockSize * (maxBlockSize - 1) / 2` pairs per block). |
| Mapper output | `<idA>\t<idB>` -> `<blocking key>\t<candidate JSON>`. |
| Combiner | `PairDedupCombiner`. |
| Partitioner | `StableKeyPartitioner`. |
| Reducer input, output | As J04: one MatchCandidate per pair (a pair that met in several coauthor sub-blocks keeps the smallest key) to `candidates/match-candidate-v4`. |
| Counters | As J04. |
| Reject conditions | As J04. |
| Reducers | `forJob("candidates")`. |
| S3 prefixes | Out: `.../run=<hex>/J06-candidates/`. |
| Test fixture | `PipelineSuite`; `KeysAndPartitionsSuite` (candidate shape and features). |

### J07 PublicationTeamJob (`J07-teams`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `works` (J01 DBLP works only; the graph is built from DBLP teams) and `raw-refs` (J01 `raw-refs/raw-ref-v2`). |
| Input key, value | Line offset; WorkRecord JSON, or a raw-ref line. |
| Mapper | One `core` AuthorPaperRecord (`author-paper-v1`) per author position (mention ID, work ID, position, raw and normalized name, year, team size, ORCID, provenance); a work without authors emits a no-author marker. The whole team (every author-paper record and the MentionTeam built from them) is validated before anything is emitted; a failure is one `CONTRACT_VALIDATION_FAILED` reject for the work. |
| Mapper output | `<work id>\t<author class>\t<source record id>\t<author position, 7 digits>` -> `A\t<source record id>\t<author-paper JSON>` (author class `A`) or `N\t<source record id>\t<work JSON>` (author class `N`, a work without authors); `"A" < "N"`, so every record with authors sorts before every record without. A raw-ref line -> key `<work id>\t<author class from the line>\t<source record id>\t` (empty position field, so it sorts just before that record's rows) and value `R\t<source record id>\t<RawText.encode>`. An unreadable raw-ref line is counted (`UNREADABLE_RAW_REFS`) and skipped. |
| Combiner | None. |
| Partitioner | `WorkIdPartitioner` (work ID field only); grouping comparator `WorkIdGroupingComparator` (secondary sort: one reduce call per work ID, rows sorted by source record ID in UTF-8 byte order, then by position). |
| Reducer input, output | Per work ID, streamed: the work record with the smallest source record ID among the records with authors is kept (Q3 ruling: when DBLP records share a DOI, the smallest DBLP key is kept; Phase 4 review Q4: among records with authors, so a smaller key without authors never costs the work its team; only when no record has authors is the smallest one a `NO_AUTHORS` reject); its author-paper records are written to `author-papers/author-paper-v1` as they arrive (positions must arrive as 0..n-1) and one `core` MentionTeam (`mention-team-v1`, mention IDs in author order) is written to `teams/mention-team-v1` at the end. Every other source record with the same work ID, with or without authors, is one `DUPLICATE_RECORD` reject built from its first row; its other rows are skipped, never buffered. `DUPLICATE_RECORD` and `NO_AUTHORS` rejects carry the excerpt and `rawHash` of the source record's raw XML record, taken from its raw-ref row. Without a raw-ref row (for example when raw refs are not given as input), a reject carries neither field and is counted in `REJECTS_WITHOUT_RAW_TEXT`; it never carries a hash of derived JSON. Reducer memory: only the kept team's mention IDs, bounded by the team size, which `pipeline.dblp.maxRecordBytes` bounds (every author is an element of one record); duplicates cost no memory. Teams over `giantTeamThreshold` are counted and listed in `oversize-teams/oversize-team-v1` with their pair count and `expanded` (always `true` since D69: every team is expanded in full, large ones in chunks). |
| Counters | Required set (`ACCEPTED_RECORDS` = teams, `OVERSIZE_AUTHOR_TEAMS`); detail `AUTHOR_PAPER_RECORDS`, `RAW_REF_RECORDS`, `UNREADABLE_RAW_REFS`, `REJECTS_WITHOUT_RAW_TEXT`. |
| Reject conditions | `NO_AUTHORS`, `DUPLICATE_RECORD`, `CONTRACT_VALIDATION_FAILED`. |
| Reducers | `forJob("teams")`. |
| S3 prefixes | Out: `.../run=<hex>/J07-teams/`. |
| Test fixture | `fixtures/dblp/mini.xml` through J01; four records sharing one DOI (`JobsIntegrationSuite`); `PairExpansionSuite`. |

### J08 CoauthorPairExpansionJob (`J08-pairs`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `teams` (J07). |
| Input key, value | Line offset; MentionTeam JSON. |
| Mapper | `PairExpansion.pairs`: every position pair `i < j` of a team of n positions, exactly `n * (n - 1) / 2` `core` MentionPairCandidates (`mention-pair-candidate-v1`): canonical mention order (`mentionA < mentionB`), both author positions, work ID, year, team size, and the team's provenance. Lazy (never materializes a team's pairs). Every team is expanded in full and never truncated (D69). A team with more than `maxPairExpansionPerWork` pairs is chunked: its pairs, in row-major order (`PairExpansion.pairIndex`), are cut into blocks of `maxPairExpansionPerWork` consecutive pairs, each block its own reduce group (counter `CHUNKED_TEAMS`). Before D69 such a team got no pairs and was listed in `unexpanded-teams/unexpanded-team-v1`, which is no longer written. Teams over `giantTeamThreshold` are counted. See `README.md`, "Large teams and skew". |
| Mapper output | `<work id>\t<low position, 7 digits>\t<high position, 7 digits>` -> `<n>\t<low>\t<high>\t<pair JSON>`; for a chunked team the key is `<work id>\t#<block>\t<low>\t<high>`. |
| Combiner | None. |
| Partitioner | `PairGroupPartitioner` (the key group: work ID field, plus the `#<block>` field of a chunked team; for an unchunked team exactly the work-ID partition used before D69); grouping comparator `PairGroupingComparator` (secondary sort: one reduce call per work, or per block of a chunked team, pairs sorted by position). |
| Reducer input, output | Streams each group's pairs (nothing buffered; constant memory per call), checks they are strictly increasing (distinct) and number exactly `n * (n - 1) / 2` for an unchunked work; for block `b` of a chunked team, checks that the pairs carry the consecutive row-major indexes starting at `b * maxPairExpansionPerWork` and number exactly that block's size (a mismatch fails the job). Writes `pairs/mention-pair-candidate-v1`. |
| Counters | Required set (`EMITTED_PAIRS`, `OVERSIZE_AUTHOR_TEAMS`); detail `SINGLE_AUTHOR_TEAMS`, `CHUNKED_TEAMS` (mapper), `PAIR_BLOCKS` (reduce groups of chunked teams), `TEAMS_EXPANDED` (each team once). `UNEXPANDED_TEAMS` is no longer counted. |
| Reject conditions | `CONTRACT_VALIDATION_FAILED` on decode. |
| Reducers | `forJob("pairs")`. |
| S3 prefixes | Out: `.../run=<hex>/J08-pairs/`. |
| Test fixture | `PairExpansionSuite` (1, 2, 3, 5, and 120 authors; pair indexes, blocks, chunk keys), `JobsIntegrationSuite` (pairs per work; a 5-author team chunked at cap 3 into 4 blocks over 3 reducers gives exactly the records of an unchunked run). |

### J09 GraphCandidateExportJob (`J09-graph-export`)

| Item | Contract |
|---|---|
| Input format | `TaggedInputFormat`: `work` (J01, J02), `venue` (J01), `author-paper`, `mention-team` (J07), `mention-pair` (J08), `profile`, `topic`, `institution`, `work-text` (J02). |
| Input key, value | Line offset; record JSON. |
| Mapper | Decodes and validates every record against its `core` contract; keys it by its export directory and sort ID. |
| Mapper output | `<export directory>\t<sort id>` -> record JSON. Directories (Hive-style partitions that Spark discovers): `works/work-v2/source=<dataset>/year=<y or unknown>`, `author-papers/author-paper-v1/year=<y>`, `teams/mention-team-v1/year=<y>`, `pairs/mention-pair-candidate-v1/year=<y>`, `profiles/source-author-profile-v1/source=<dataset>`, `venues/venue-v2`, `topics/topic-v2`, `institutions/institution-v2`, `work-texts/work-text-v1`. |
| Combiner | None. |
| Partitioner | `StableKeyPartitioner` (directory plus sort ID, so a partition directory is spread over reducers). |
| Reducer input, output | Writes each record into its directory (values of one key sorted; exact repeats counted `DUPLICATE_RECORDS` and written once). MatchCandidates are not exported: Phase 5 reads them from J04 and J06; Spark consumes resolved links. |
| Counters | Required set; detail `EXPORTED_<TYPE>`. |
| Reject conditions | `CONTRACT_VALIDATION_FAILED`. |
| Reducers | `forJob("export")`. |
| S3 prefixes | Out: `s3://{graph_bucket}/hadoop-export/snapshot=dblp-<snapshot>/run=<hex>/` (Phase 12 template). |
| Test fixture | `PipelineSuite`. |

The S3 prefixes above are templates for Phase 12 (bucket names come from configuration; nothing is
written to S3 in Phase 4). The EMR smoke-run script belongs to `infra-engineer`.

## 4. Local bounded pipeline

Run from the repository root. `Test/runMain` puts the Provided Hadoop libraries on the classpath.
Paths are relative to `pipeline.local.inputRoot` (`datasets`); outputs go under
`pipeline.local.outputRoot` (`target/scholarchain-local`). With `SCHOLARCHAIN_CONFIG_FILE` unset,
the run loads `config/local-placeholders.conf` (placeholder names only).

```bash
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedPipeline --attempt 1 --code-version <revision> --dblp 2026-11-01=downloads/dblp/release-2026-11-01/dblp-2026-11-01.xml.gz.prefix-16777216 --dtd samples/dblp/dblp.dtd --openalex-works 2026-10-14=samples/openalex/works-snapshot-2026-10-14-head.jsonl --openalex-works api-2026-11-13=samples/openalex/works-linked-dblp.jsonl --openalex-authors api-2026-11-13=samples/openalex/authors-linked-dblp.jsonl --crossref-works api-2026-11-13=samples/crossref/works-linked-dblp.jsonl --orcid 2026-10-13=samples/orcid"
```

The local job runner runs at most `pipeline.local.maxTasks` (configuration, PROVISIONAL default 2;
ruling 4) map and reduce tasks at once.

The run prints the run ID, the code digest, and the root, each job's counters (required, detail,
and Hadoop task counters), rejects by stage and reason with examples, the maximum team size, the
largest pair expansion, the largest blocking group and largest emitted block, the SHA-256 of
`run-outputs.json`, and one digest line per output (from `run-outputs.json`). Every job runs in
this invocation. Rerunning the same command into the same output root is refused (ruling 10): use
a new `--attempt`, or another output root.

Determinism check: rerun the same command with another output root (the run ID does not depend on
the output root), then compare the two `run-outputs.json` files (byte-identical for equal output)
or every output digest:

```bash
SCHOLARCHAIN_PIPELINE_LOCAL_OUTPUT_ROOT=target/scholarchain-local-rerun sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedPipeline <same arguments>"
sha256sum target/scholarchain-local/snapshot=dblp-2026-11-01/run=<hex>/run-outputs.json target/scholarchain-local-rerun/snapshot=dblp-2026-11-01/run=<hex>/run-outputs.json
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.OutputDigest target/scholarchain-local/snapshot=dblp-2026-11-01/run=<hex> target/scholarchain-local-rerun/snapshot=dblp-2026-11-01/run=<hex>"
```

`OutputDigest` digest per output (`<stage>/<name>/<schema version>`): partition count, record count,
and SHA-256 over the sorted per-record SHA-256 digests (each covering the record's partition
subdirectory and bytes).

## 5. Known limits

- The DBLP per-record byte limit is configuration `pipeline.dblp.maxRecordBytes` (ruling 7).
  `PipelineSettings.DefaultMaxRecordBytes` (16 MiB) is only the limit of a DBLP reader used
  outside any pipeline job (a bare Hadoop configuration without `scholarchain.stageId`, as in
  reader tests); a pipeline job configuration or task without the key fails (review H5). A hadoop
  test fails if the constant drifts from the configuration default.
- `NestingLimits.MaxDepth` (256 levels) is a structural safety constant, not a configuration key.
- Split alignment costs one sequential read of each multi-split uncompressed DBLP file in the
  driver. Gzip input (the DBLP release) is one split and is not scanned in the driver.
- A DBLP record with no closing tag before the end of the input takes the rest of the input as
  one `truncated` record (a following top-level start tag ends it earlier, as `unterminated`).
- A blocking-key reject (`UNPARSEABLE_BLOCKING_KEYS`) costs the entity the candidates of that one
  key only; the reject is the record of it. No validated input is known to reach it after the
  `core` DOI fix (D1); the J03 and J05 reducer group rejects are defensive.
- J08 treats a pair that fails `core` validation, a pair out of order, or a pair count other than
  `n * (n - 1) / 2` as an internal invariant failure and fails the job: J08 reads only teams that
  J07 validated, so no input record reaches it.
- `CodeDigest` reads the compiled class directories (or jars) of `core`, `entityResolution`, and
  `hadoop`. It assumes the compiler output is byte-identical for identical sources (true for the
  pinned Scala 3.3.7 build in local runs); two builds that differ only in class-file bytes get
  different run IDs, which is safe (no reuse) but costs a rerun.
- Venue strings given to `BlockingKeys` and `MatchFeatures` are venue IDs (`dblp-venue:...`,
  `openalex:S...`), so venue keys match within a source, rarely across sources.
- `dblpPersonKey` is not set on feature inputs (DBLP XML has no person key; raw names with homonym
  numbers are compared by `MatchFeatures` through `dblp_suffix_conflict`).
- Exact-identifier groups over `maxBlockSize` (for example a prolific ORCID) become oversize markers
  under the `entityResolution` policy, so their mentions get no exact-ID candidates from that key.
