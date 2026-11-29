]633;E;echo "# Phase 14 subset uploader: agent report (recorded verbatim by the human from the orchestrator's scratchpad)";03600dc1-a810-4e2f-a8a7-0b2c7fb8a3f1]633;C# Phase 14 subset uploader: agent report (recorded verbatim by the human from the orchestrator's scratchpad)

STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: docs/agent-runs/phase-14/prompt-subset-upload-main.md, Step 1 (runnable vector-subset uploader main)
FILES CREATED:
- /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/SubsetUploadMain.scala
- /home/rezas/ScholarChain/modules/storage/src/test/scala/scholarchain/storage/SubsetUploadMainSuite.scala
FILES MODIFIED:
- /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/SubsetUpload.scala
- /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/objectstore/S3ObjectBackend.scala
COMMANDS RUN:
- sbt -batch "storage/compile"  (success)
- sbt -batch "storage/testOnly scholarchain.storage.SubsetUploadMainSuite scholarchain.storage.SubsetUploadSuite scholarchain.storage.LiveAdapterSuite"  (21 passed, 0 failed)
- SCHOLARCHAIN_ENVIRONMENT=course sbt -batch "storage/runMain scholarchain.storage.vector.SubsetUploadMain ... --dry-run"  (exit 0, no network call)
- sbt -batch check  (exit=0, after the last edit)
- No AWS CLI or SDK call was made. The dry run never builds an AWS client.
TEST RESULTS:
New suite SubsetUploadMainSuite, 10 tests, all pass. They use fakes only:
- Argument validation. A missing --bucket, --manifest-key, --region, or --expect-manifest-sha256 is refused with exit 2. So are an unknown flag, a repeated flag, a bad bucket name, a bad manifest key, a bad SHA, a --text-root that is not a 'rag' directory, and a missing --ledger-dir without --dry-run. The target is never opened and no ledger folder is created.
- Refusals before any client is built (exit 2, zero objects, target never opened): a wrong manifest SHA-256, a wrong model version, a configured SCHOLARCHAIN_RAG_BUCKET that differs from --bucket, and a manifest key whose run= segment names another graph run.
- The dry run never opens the target. It reports counts and bytes: 5 files and their exact bytes, 6 texts. A missing local text in a dry run gives exit 1, still without opening the target.
- Upload, then rerun. The first run puts 5 files and 6 texts and writes 2 ledger rows. The rerun skips all 5 files and all 6 texts as identical, puts 0, makes no new putIfAbsent calls, and exits 0. The ledger file exists in the local folder.
- One conflicting text gives exit 1, and the existing object is never overwritten.
- A put that keeps failing with a transient error is attempted exactly maxAttempts (5) times with 4 backoff sleeps. Then the run exits 1, retries are reported as 4, and the object is absent.
- At most 2 puts are in flight at once (measured by a concurrency-counting backend).
- A textParallelism outside [1, 2] is refused before any write.
- S3 classification: an SdkClientException caused by a SocketException("socket closed"), or by a nested UncheckedIOException, is transient. A cause-less SdkClientException, or one caused by IllegalArgumentException, is not. This test fails on the old code, because SdkClientException.retryable() always returns false (checked in the sdk-core 2.46.12 bytecode).
Existing SubsetUploadSuite (7 tests) and LiveAdapterSuite (4 tests, including the no-hardcoded-Region/bucket scan) still pass.
Full sbt check tail (observed, after the last edit):
[info] Passed: Total 82, Failed 0, Errors 0, Passed 82
[info] Passed: Total 344, Failed 0, Errors 0, Passed 344, Ignored 1
[info] Passed: Total 332, Failed 0, Errors 0, Passed 332
[info] Passed: Total 101, Failed 0, Errors 0, Passed 101
[info] Passed: Total 183, Failed 0, Errors 0, Passed 183
[info] Passed: Total 140, Failed 0, Errors 0, Passed 140
[info] Passed: Total 171, Failed 0, Errors 0, Passed 171, Ignored 1
[info] Passed: Total 515, Failed 0, Errors 0, Passed 515
[info] Passed: Total 62, Failed 0, Errors 0, Passed 62
[info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
[info] verifySparkClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
[info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
[info] markTestRun: updated /home/rezas/ScholarChain/.claude/.last-test-run
[success] Total time: 1191 s (0:19:51.0), completed Nov 29, 2026, 3:26:41 PM
VALIDATION RESULTS:
Local dry run on the real snapshot (exit 0, "networkCalls": 0):
- manifestSha256 9429aafff98d0a482af774ab77cf272a76de790fcc25a651b97bad898398d14d (equals the sha256sum of the local manifest and subset-build-report.json manifestSha256)
- runId sc:run:9429aafff98d0a482af774ab77cf272a76de790fcc25a651b97bad898398d14d
- graphRunId sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11
- embeddingModelVersion voyage-4/1024/float (equals the configured one)
- snapshotFiles: wouldPut 11, bytes 47314967 (10 index files, then the manifest last, 2668 bytes)
- texts: wouldPut 10000, bytes 8911741, failedLocalChecks 0. Every text is present, hash-verified against its .scmeta, decodes, and matches the vector's textHash.

Ports and adapters:
- Main: scholarchain.storage.vector.SubsetUploadMain. It calls only SubsetUploader.plan (the dry run and pre-check) and SubsetUploader.upload (the only write path). There is no second upload path.
- SubsetUploader.upload has two new optional parameters:
  - expectedManifestSha256: checked after the snapshot loads and before any write.
  - textParallelism: 1..2, at most MaxParallelPuts = 2 puts in flight. Snapshot files stay sequential and the manifest is still put last.
  Existing callers are unchanged.
- New SubsetUploader.plan: the same local checks as the upload, with no target.
- S3ObjectBackend.ragStore(bucket, region, apiCallTimeoutMs, retry, emulator) is a RAG-only live store. The bucket and Region come from the arguments. The retry policy and API call timeout come from configuration. Credentials come from the default chain and are never read or printed. Any other bucket role is refused.
- S3ObjectBackend.transientClientFailure: client failures caused by I/O errors (socket closed or reset, broken pipe, read timeout) are now retried by the configured bounded policy, storage.retry: 5 attempts, 200 ms base, 5000 ms cap, full jitter. This covers window 1's AWS_IO_SOCKET_CLOSED class. All retried S3 calls are idempotent: head, get, list, and the create-only If-None-Match put.

Idempotency keys:
- Object key plus content SHA-256 (sc-sha256 user metadata). An identical object is skipped as identical. A different object at the key is a conflict and is never overwritten.
- RunLedger rows are keyed by sc:run:<manifest SHA-256>: step#001 and load#s3.

Metadata on every object: sc-sha256, sc-run-id, sc-schema-version, sc-source.
- Snapshot files: graph run, vector-subset-v1, vector-subset/selection=<hash>.
- Texts: the local provenance from the Phase 8 sidecar.

Text source, from code and config: target/embeddings/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/objects/rag
- This is config vectorSubset.serving.textLocalRoot.
- VectorSubsetBuilder verifies texts at <vectorSubset.sourceRunDir>/objects/rag.
- Each textKey (texts/<index>/run_id=<hex>/<hash>.json) resolves under it, with a .scmeta sidecar beside it.

RunLedger: a local option, --ledger-dir <folder>. It is a FileDynamoBackend serving only RunLedger: append-only, conditional-write semantics through KeyValueTable, reopened on rerun. The services never read RunLedger: they read only the snapshot (vector_subset_s3_key) and the texts. So no DynamoDB table is needed and the uploader makes no DynamoDB call.

Output:
- One JSON report on stdout with per-category counts: snapshotFiles and texts, each with put, skippedIdentical, failed (conflicts + rejected + errors), bytesWritten, bytesTotal, and problem samples. It also has ledger counts and retries.
- Exit codes: 0 when everything succeeded, 1 when any object or ledger row failed or a local text fails its checks (nothing put in the latter case), 2 when refused (nothing put, no network call).

EXACT HUMAN COMMANDS FOR THE WINDOW. Run them from the repository root. <course AWS profile> is the profile you use for the course account (no profile name is recorded in the repository).
Leave SCHOLARCHAIN_RAG_BUCKET and AWS_REGION unset, or set them to the same values. A configured bucket or Region that differs is refused.
SCHOLARCHAIN_STORAGE_API_CALL_TIMEOUT_MS=300000 gives each large put up to 5 minutes instead of the 30 s default. The allowed range is 100..600000.

Dry run (no network call):
SCHOLARCHAIN_ENVIRONMENT=course sbt "storage/runMain scholarchain.storage.vector.SubsetUploadMain --bucket scholarchain-course-rag-uzair-1124 --region us-east-2 --manifest-key vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot/vector-subset-manifest.json --snapshot-dir target/vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot --text-root target/embeddings/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/objects/rag --expect-manifest-sha256 9429aafff98d0a482af774ab77cf272a76de790fcc25a651b97bad898398d14d --dry-run"

Upload:
AWS_PROFILE=<course AWS profile> SCHOLARCHAIN_ENVIRONMENT=course SCHOLARCHAIN_STORAGE_API_CALL_TIMEOUT_MS=300000 sbt "storage/runMain scholarchain.storage.vector.SubsetUploadMain --bucket scholarchain-course-rag-uzair-1124 --region us-east-2 --manifest-key vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot/vector-subset-manifest.json --snapshot-dir target/vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot --text-root target/embeddings/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/objects/rag --expect-manifest-sha256 9429aafff98d0a482af774ab77cf272a76de790fcc25a651b97bad898398d14d --ledger-dir target/vector-subset-upload/ledger-run=9429aafff98d0a482af774ab77cf272a76de790fcc25a651b97bad898398d14d"

A rerun of the same command is safe: identical objects are skipped.
ASSUMPTIONS:
- RunLedger is not required for the services to work. The services read the snapshot through vector_subset_s3_key and the texts by textKey from the RAG bucket. So the uploader records RunLedger in a local folder rather than DynamoDB.
- SCHOLARCHAIN_ENVIRONMENT is the only environment variable the configuration needs for this main (observed in the local dry run). The embedding model version (voyage-4/1024/float), dimension, index names, retry policy, and timeout come from config/scholarchain.conf.
- The expected manifest SHA-256 comes from subset-build-report.json (manifestSha256), which I confirmed with sha256sum.
RISKS:
- If window 1's `aws s3 sync` objects still exist under the manifest prefix, the rerun will NOT skip or overwrite them. They carry no sc-sha256 metadata, so each is a conflict, the manifest is not put, and the run exits 1. In that case the human must decide: either use a fresh bucket or prefix, or remove the objects through the approved cleanup path. Agents never delete objects. If the bucket was recreated after the window-1 cleanup, this does not apply.
- A put whose response was lost after S3 stored it is retried, sees the failed precondition, and is reported as skipped-identical rather than put. The counts stay correct in total, but "put" may undercount in that case.
- Throughput was not measured against AWS. About 10,000 texts each need 1 to 3 S3 calls with 2 workers, so expect minutes, not seconds, depending on latency.
- LiveDynamoBackend has the same SdkClientException.retryable() gap. It is not used by this uploader and was not changed in this step.
- sbt runMain runs in the sbt JVM (not forked), so a non-zero exit code ends sbt with that code. That is intended.
MANUAL ACTION REQUIRED:
- In the window, the human runs the upload command above with the course AWS profile, and pastes the JSON report and exit code.
- Before uploading, check whether window-1 objects remain under vector-subset/run=e45b.../snapshot/. If they do, see RISKS.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Step 2 code-reviewer (one round), then the human-run upload in window 2.
