]633;E;echo "# Phase 14 subset uploader: review (recorded verbatim by the human)";03600dc1-a810-4e2f-a8a7-0b2c7fb8a3f1]633;C# Phase 14 subset uploader: review (recorded verbatim by the human)

**Verdict: APPROVE.** I found no critical or major findings. Two minor, non-blocking notes are listed below.

All six checks the work order asks for pass on the actual files:

1. **One upload path.** The main writes only through `SubsetUploader.upload` (`SubsetUploadMain.scala:352`). The dry run uses `SubsetUploader.plan` (`:306`), which reads only local files and has no target. There is no other upload code.
2. **Wrong inputs are refused.** Missing, repeated or unknown flags and badly formed values are refused (`:65-154`). So are a configured bucket or Region that differs from the arguments (`:293-301`), a wrong manifest SHA-256 or model version (`SubsetUpload.scala:93-113`), and a manifest key that names another run (`SubsetUploadMain.scala:309-316`). All of these happen before the S3 client is built, and all exit 2.
3. **The dry run makes no network call.** The dry-run branch returns at `:319-321`, before `upload`. Only `upload` creates the ledger or the S3 client (`openLedger` at `:338`, `deps.openTarget` at `:342`). The test at `SubsetUploadMainSuite.scala:148-173` checks `opened == 0`.
4. **Retries are bounded.** The SDK's own retries are off (`AwsClients.scala:225`). The only retry is the configured `RetryPolicy.maxAttempts`. The new check for dropped connections (`S3ObjectBackend.scala:146-155`) treats an I/O cause as retryable, looking at most 16 causes deep. Retrying a put is safe because it uses `ifNoneMatch("*")` (`:89`): a repeated put gets a 412 and is then compared by SHA-256, so nothing is overwritten. At most 2 puts run at once (`SubsetUpload.scala:173-177`, `:357-368`).
5. **No credentials are read or printed.** Credentials come from the default chain and nothing logs them. Error output contains only exception class names and messages.
6. **The tests would catch broken behaviour.**
   - A dry run that opened the target would fail the `opened == 0` checks.
   - A rerun that put again would fail the unchanged put-count check (`:196`).
   - Unbounded or missing retries would fail the exact-count checks (`:247-249`).
   - A third concurrent put would fail the 2-put limit check (`:260`).
   - Without the new dropped-connection check, `:289`/`:294` would fail.
   - An overwritten conflicting object would fail `:211`.

**Minor (non-blocking), owner `storage-engineer`:**
- `SubsetUploadMain.scala:252`: `"networkCalls" -> 0` is a fixed value, not a count. The Step 1 claim "networkCalls 0" is true because of how the code is structured, not because anything was measured.
- `SubsetUpload.scala:323`: a repeated put whose first response was lost is counted as skipped, not put, so `bytesWritten` can be too low. Step 1 already reported this.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/prompt-subset-upload-main.md, Step 2 (one review round)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read and Grep only)
TEST RESULTS: The evidence given is the storage-engineer's observed output: SubsetUploadMainSuite 10/10, SubsetUploadSuite 7/7, LiveAdapterSuite 4/4, and the `sbt -batch check` tail after the last edit (all suites passed, 0 failed; verifyHadoopClasspath, verifySparkClasspath and verifyPlatformPin OK; markTestRun updated; success). Dry run exit 0 with 11 snapshot files (47,314,967 bytes) and 10,000 texts (8,911,741 bytes), 0 failed local checks. This evidence supports the change. I did not run any tests (I have no shell tool).
VALIDATION RESULTS:
Verdict: APPROVE. No critical or major findings.
Files reviewed:
- /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/SubsetUploadMain.scala
- /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/vector/SubsetUpload.scala
- /home/rezas/ScholarChain/modules/storage/src/main/scala/scholarchain/storage/objectstore/S3ObjectBackend.scala
- /home/rezas/ScholarChain/modules/storage/src/test/scala/scholarchain/storage/SubsetUploadMainSuite.scala
Work-order checks, all verified in the files:
(1) One upload path: SubsetUploader.upload (SubsetUploadMain.scala:352). Dry run uses SubsetUploader.plan (:306), local only.
(2) Wrong inputs refused with exit 2 before any client is built: argument parse (:65-154); configured bucket or Region mismatch (:293-301); manifest SHA-256 or model version (SubsetUpload.scala:93-113); run segment in the key (SubsetUploadMain.scala:309-316).
(3) Dry run: returns at :319-321 before openLedger and openTarget; tests assert opened == 0.
(4) Retries bounded: SDK retries off (AwsClients.scala:225); configured RetryPolicy.maxAttempts only; the new transientClientFailure (S3ObjectBackend.scala:146-155) is safe because the put is create-only (ifNoneMatch "*", :89); at most 2 puts at once (SubsetUpload.scala:173-177, 357-368).
(5) No credential reads or prints.
(6) Tests would fail on broken behaviour (suite :117, :141, :152, :196, :211, :247-249, :260, :289-300).
Ownership: all four files are under modules/storage/**, owned by storage-engineer. No ownership violation. No build definitions changed. The test code uses temporary directories and in-memory fakes only: no process execution, no network, no credentials, no writes outside temporary directories.
Minor, non-blocking (owner storage-engineer): (m1) SubsetUploadMain.scala:252 "networkCalls" is a fixed 0, not a count. (m2) SubsetUpload.scala:323 a repeated put whose first response was lost is counted as skipped, so bytesWritten can be too low (already in the Step 1 RISKS).
ASSUMPTIONS: ConfigLoader.load and LocalObjectBackend.store make no network calls (both are existing code outside this diff and were not re-reviewed). I did not inspect a git diff, so I assume the 409-as-transient classification in S3ObjectBackend.classify predates this change.
RISKS: Objects left in the bucket by the window-1 `aws s3 sync` have no SHA-256 metadata. Each one causes a conflict, the manifest is not put, and the run exits 1 (this behaviour is correct). The upload command in the Step 1 report contains the placeholder `<course AWS profile>`, which the human must fill in. LiveDynamoBackend has the same retry gap and is not used by this uploader. Upload speed against AWS has not been tested.
MANUAL ACTION REQUIRED: Before the upload in window 2, the human checks for leftover window-1 objects under vector-subset/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/snapshot/ and fills in the AWS profile name.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate, then the human-run upload in window 2.
```
