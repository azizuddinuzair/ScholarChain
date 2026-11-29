package scholarchain.storage

import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable.ArrayBuffer

import software.amazon.awssdk.core.exception.SdkClientException

import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.SubsetFixtures.*
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** SubsetUploadMain with fakes only (no AWS): argument validation, refusals before any client is
  * built, a dry run that never opens the target, idempotent reruns, non-zero exit on any failure,
  * bounded concurrent puts, and the S3 adapter's classification of lost connections as transient.
  */
class SubsetUploadMainSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-subset-main"), deleteTree)
  private val prov = ObjectProvenance(GraphRunId, "semantic-templates-v1", "fact-files/x.jsonl")
  private val ManifestKey =
    s"vector-subset/run=$GraphHex/snapshot/${VectorSubsetContract.ManifestFileName}"

  /** Writes the small snapshot and its six texts; returns (snapshot dir, rag dir, manifest sha). */
  private def inputs(dir: Path): (Path, Path, String) =
    val snap = dir.resolve("snap")
    val (_, sha) = writeSmallSnapshot(snap)
    val (s, _) = LocalObjectBackend.store(dir.resolve("objects"), storage.retry)
    (researcherRecords ++ pathRecords).foreach { r =>
      val text = textOf(r.metadata.documentType, r.metadata.entityId)
      s.put(S3Location(BucketRole.RAG, r.metadata.textKey), textBytes(text), prov)
    }
    (snap, dir.resolve("objects").resolve("rag"), sha)

  private def argv(
      snap: Path,
      rag: Path,
      sha: String,
      ledger: Option[Path],
      dryRun: Boolean = false,
      manifestKey: String = ManifestKey,
      bucket: String = Bucket
  ): Vector[String] =
    Vector(
      "--bucket",
      bucket,
      "--region",
      "xx-test-1",
      "--manifest-key",
      manifestKey,
      "--snapshot-dir",
      snap.toString,
      "--text-root",
      rag.toString,
      "--expect-manifest-sha256",
      sha
    ) ++ ledger.toVector.flatMap(l => Vector("--ledger-dir", l.toString)) ++
      Option.when(dryRun)("--dry-run")

  /** Deps whose target is `target` (counting how often it was opened). */
  private final class Harness(
      target: Option[ObjectStore],
      expectation: SnapshotExpectations = expect,
      configuredBucket: Option[String] = None
  ):
    val opened = AtomicInteger(0)
    val out = ArrayBuffer.empty[String]
    val err = ArrayBuffer.empty[String]
    val deps = SubsetUploadMain.Deps(
      _ => expectation,
      configuredBucket,
      None,
      storage.retry,
      storage.dynamodb.batchSize,
      _ =>
        opened.incrementAndGet()
        target.toRight("no target in this test").map(t => (t, () => ()))
    )
    def run(args: Seq[String]): Int = SubsetUploadMain.run(args, deps, out += _, err += _)
    def json: ujson.Value = ujson.read(out.last)

  // ---- arguments ---------------------------------------------------------------------------------

  tmp.test("arguments: missing bucket and manifest key, bad values, unknown flags are refused") {
    dir =>
      val (snap, rag, sha) = inputs(dir)
      val h = Harness(None)
      val full = argv(snap, rag, sha, Some(dir.resolve("ledger")))
      def without(flag: String) =
        val i = full.indexOf(flag)
        full.patch(i, Nil, 2)
      assertEquals(h.run(without("--bucket")), SubsetUploadMain.ExitRefused)
      assert(h.err.exists(_.contains("--bucket is required")), h.err.mkString("\n"))
      assertEquals(h.run(without("--manifest-key")), SubsetUploadMain.ExitRefused)
      assert(h.err.exists(_.contains("--manifest-key is required")))
      assertEquals(h.run(without("--region")), SubsetUploadMain.ExitRefused)
      assertEquals(h.run(without("--expect-manifest-sha256")), SubsetUploadMain.ExitRefused)
      assertEquals(h.run(full :+ "--force"), SubsetUploadMain.ExitRefused)
      assert(h.err.exists(_.contains("unknown argument '--force'")))
      assertEquals(h.run(full ++ Vector("--bucket", Bucket)), SubsetUploadMain.ExitRefused)
      assert(h.err.exists(_.contains("--bucket is repeated")))
      assertEquals(h.run(argv(snap, rag, sha, None)), SubsetUploadMain.ExitRefused)
      assert(h.err.exists(_.contains("--ledger-dir is required unless --dry-run")))
      assertEquals(
        h.run(argv(snap, rag, sha, None, manifestKey = "subset.json")),
        SubsetUploadMain.ExitRefused
      )
      assertEquals(
        h.run(argv(snap, rag, sha, None, bucket = "Not_A_Bucket")),
        SubsetUploadMain.ExitRefused
      )
      assertEquals(h.run(argv(snap, rag, "abc", None)), SubsetUploadMain.ExitRefused)
      assertEquals(h.run(argv(snap, rag.getParent, sha, None)), SubsetUploadMain.ExitRefused)
      assert(h.err.exists(_.contains("--text-root must be the 'rag' directory")))
      assertEquals(h.opened.get, 0)
      assert(!Files.exists(dir.resolve("ledger")))
  }

  tmp.test("refusals: wrong manifest SHA-256, wrong model version, another bucket or run") { dir =>
    val (snap, rag, sha) = inputs(dir)
    val (target, backend) = ObjectStore.inMemory(storage.retry)
    val ledger = Some(dir.resolve("ledger"))
    val other = "0" * 64
    val h = Harness(Some(target))
    assertEquals(h.run(argv(snap, rag, other, ledger)), SubsetUploadMain.ExitRefused)
    assert(h.err.exists(_.contains("manifest SHA-256 mismatch")), h.err.mkString("\n"))
    val wrongModel = Harness(Some(target), expect.copy(embeddingModelVersion = "fake:other/4"))
    assertEquals(wrongModel.run(argv(snap, rag, sha, ledger)), SubsetUploadMain.ExitRefused)
    assert(wrongModel.err.exists(_.contains("model version mismatch")))
    val otherBucket = Harness(Some(target), configuredBucket = Some(OtherBucket))
    assertEquals(otherBucket.run(argv(snap, rag, sha, ledger)), SubsetUploadMain.ExitRefused)
    val otherRunKey =
      s"vector-subset/run=$other/snapshot/${VectorSubsetContract.ManifestFileName}"
    assertEquals(
      h.run(argv(snap, rag, sha, ledger, manifestKey = otherRunKey)),
      SubsetUploadMain.ExitRefused
    )
    assert(h.err.exists(_.contains("names run")))
    assertEquals(h.opened.get + wrongModel.opened.get + otherBucket.opened.get, 0)
    assertEquals(backend.objectCount, 0)
    assert(!Files.exists(dir.resolve("ledger")))
  }

  // ---- dry run -----------------------------------------------------------------------------------

  tmp.test("dry run: lists counts and bytes from local files and never opens the target") { dir =>
    val (snap, rag, sha) = inputs(dir)
    val h = Harness(None)
    assertEquals(h.run(argv(snap, rag, sha, None, dryRun = true)), SubsetUploadMain.ExitOk)
    assertEquals(h.opened.get, 0)
    val j = h.json
    assertEquals(j("mode").str, "dry-run")
    assertEquals(j("manifestSha256").str, sha)
    assertEquals(j("snapshotFiles")("wouldPut").num, 5.0)
    val fileBytes =
      Files.walk(snap).filter(Files.isRegularFile(_)).mapToLong(Files.size(_)).sum.toDouble
    assertEquals(j("snapshotFiles")("bytes").num, fileBytes)
    assertEquals(j("snapshotFiles")("objects").arr.last("key").str, ManifestKey)
    assertEquals(j("texts")("wouldPut").num, 6.0)
    assertEquals(j("texts")("failedLocalChecks").num, 0.0)
    assert(j("texts")("bytes").num > 0)
  }

  tmp.test("dry run: a missing local text gives a non-zero exit, still without the target") { dir =>
    val (snap, rag, sha) = inputs(dir)
    Files.delete(rag.resolve(researcherRecords(1).metadata.textKey))
    val h = Harness(None)
    assertEquals(h.run(argv(snap, rag, sha, None, dryRun = true)), SubsetUploadMain.ExitFailed)
    assertEquals(h.opened.get, 0)
    assertEquals(h.json("texts")("failedLocalChecks").num, 1.0)
  }

  // ---- upload ------------------------------------------------------------------------------------

  tmp.test("upload: puts everything; a rerun skips identical objects; RunLedger is local") { dir =>
    val (snap, rag, sha) = inputs(dir)
    val (target, backend) = ObjectStore.inMemory(storage.retry)
    val ledger = dir.resolve("ledger")
    val h = Harness(Some(target))
    assertEquals(h.run(argv(snap, rag, sha, Some(ledger))), SubsetUploadMain.ExitOk)
    val first = h.json
    assertEquals(first("snapshotFiles")("put").num, 5.0)
    assertEquals(first("texts")("put").num, 6.0)
    assertEquals(first("snapshotFiles")("failed").num + first("texts")("failed").num, 0.0)
    assertEquals(first("ledger")("written").num, 2.0)
    assertEquals(backend.objectCount, 11)
    val puts = backend.putIfAbsentCalls
    assertEquals(h.run(argv(snap, rag, sha, Some(ledger))), SubsetUploadMain.ExitOk)
    val second = h.json
    assertEquals(second("snapshotFiles")("skippedIdentical").num, 5.0)
    assertEquals(second("texts")("skippedIdentical").num, 6.0)
    assertEquals(second("snapshotFiles")("put").num + second("texts")("put").num, 0.0)
    assertEquals(second("texts")("bytesWritten").num, 0.0)
    assertEquals(backend.putIfAbsentCalls, puts)
    assertEquals(h.opened.get, 2)
    assert(Files.isRegularFile(ledger.resolve(s"${DynamoTable.RUN_LEDGER.logicalName}.jsonl")))
    assert(VectorSubsetSnapshot.readObjects(target, ManifestKey, expect).isRight)
  }

  tmp.test("upload: one conflicting text gives a non-zero exit and is never overwritten") { dir =>
    val (snap, rag, sha) = inputs(dir)
    val (target, _) = ObjectStore.inMemory(storage.retry)
    val loc = S3Location(BucketRole.RAG, researcherRecords(0).metadata.textKey)
    target.put(loc, "other".getBytes, prov)
    val h = Harness(Some(target))
    assertEquals(h.run(argv(snap, rag, sha, Some(dir.resolve("ledger")))), 1)
    assertEquals(h.json("texts")("conflicts").num, 1.0)
    assertEquals(h.json("texts")("put").num, 5.0)
    assertEquals(target.get(loc).toOption.flatten.map(o => String(o.byteArray)), Some("other"))
  }

  /** Delegates to `inner`; every put of a key containing `failKey` throws a transient failure, and
    * the largest number of puts in flight at once is recorded.
    */
  private final class FlakyBackend(inner: InMemoryObjectBackend, failKey: Option[String])
      extends ObjectBackend:
    private val inFlight = AtomicInteger(0)
    val maxInFlight = AtomicInteger(0)
    val failedPuts = AtomicInteger(0)
    def head(l: S3Location) = inner.head(l)
    def get(l: S3Location) = inner.get(l)
    def list(p: S3Location, n: Int) = inner.list(p, n)
    def putIfAbsent(l: S3Location, b: Array[Byte], m: Map[String, String], s: String): Boolean =
      val now = inFlight.incrementAndGet()
      maxInFlight.accumulateAndGet(now, math.max)
      try
        Thread.sleep(25)
        if failKey.exists(l.key.contains) then
          failedPuts.incrementAndGet()
          throw TransientStorageException("injected: socket closed")
        inner.putIfAbsent(l, b, m, s)
      finally inFlight.decrementAndGet()

  tmp.test("upload: a put that keeps failing is retried boundedly, then exit is non-zero") { dir =>
    val (snap, rag, sha) = inputs(dir)
    val inner = InMemoryObjectBackend()
    val failing = researcherRecords(2).metadata.textKey
    val flaky = FlakyBackend(inner, Some(failing))
    val (retrier, sleeps) = recordingRetrier()
    val target = HashCheckedObjectStore(flaky, retrier)
    val h = Harness(Some(target))
    assertEquals(h.run(argv(snap, rag, sha, Some(dir.resolve("ledger")))), 1)
    val j = h.json
    assertEquals((j("texts")("put").num, j("texts")("errors").num), (5.0, 1.0))
    assertEquals(flaky.failedPuts.get, storage.retry.maxAttempts)
    assertEquals(sleeps.size, storage.retry.maxAttempts - 1)
    assertEquals(j("retries").num, (storage.retry.maxAttempts - 1).toDouble)
    assert(inner.head(S3Location(BucketRole.RAG, failing)).isEmpty)
  }

  tmp.test("upload: at most two puts are in flight at once") { dir =>
    val (snap, rag, sha) = inputs(dir)
    val inner = InMemoryObjectBackend()
    val flaky = FlakyBackend(inner, None)
    val h = Harness(Some(HashCheckedObjectStore(flaky, Retrier.system(storage.retry))))
    assertEquals(h.run(argv(snap, rag, sha, Some(dir.resolve("ledger")))), 0)
    assertEquals(inner.objectCount, 11)
    assert(flaky.maxInFlight.get <= SubsetUploader.MaxParallelPuts, flaky.maxInFlight.get)
    assert(flaky.maxInFlight.get >= 1)
  }

  test("uploader: a text parallelism outside [1, 2] is refused before any write") {
    val (target, backend) = ObjectStore.inMemory(storage.retry)
    val (texts, _) = ObjectStore.inMemory(storage.retry)
    val (tables, _) =
      scholarchain.storage.keyvalue.KeyValueTables.inMemory(storage.dynamodb, storage.retry)
    val r = SubsetUploader.upload(
      java.nio.file.Paths.get("target/none"),
      expect,
      ManifestKey,
      target,
      texts,
      tables.runLedger,
      textParallelism = 3
    )
    assert(r.left.exists(_.contains("textParallelism")))
    assertEquals(backend.objectCount, 0)
  }

  // ---- S3 adapter --------------------------------------------------------------------------------

  test("S3 adapter: a lost connection is transient, other client failures are permanent") {
    val closed = SdkClientException.create(
      "Unable to execute HTTP request: socket closed",
      java.net.SocketException("socket closed")
    )
    assert(S3ObjectBackend.transientClientFailure(closed))
    val nested = SdkClientException.create(
      "wrapped",
      IllegalStateException("outer", java.io.UncheckedIOException(java.io.IOException("reset")))
    )
    assert(S3ObjectBackend.transientClientFailure(nested))
    assert(!S3ObjectBackend.transientClientFailure(SdkClientException.create("bad request")))
    assert(
      !S3ObjectBackend.transientClientFailure(
        SdkClientException.create("no region", IllegalArgumentException("x"))
      )
    )
  }
