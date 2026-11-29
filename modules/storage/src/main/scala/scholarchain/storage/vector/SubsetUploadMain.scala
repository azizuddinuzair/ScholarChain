package scholarchain.storage.vector

import java.nio.file.{Files, Path, Paths}
import java.time.Instant

import scala.util.control.NonFatal

import scholarchain.core.config.{ConfigLoader, RetryPolicy, ScholarChainConfig}
import scholarchain.core.storage.DynamoTable
import scholarchain.storage.{Problem, Retrier, WriteReport}
import scholarchain.storage.keyvalue.{FileDynamoBackend, ItemCodecs, KeyValueTable}
import scholarchain.storage.objectstore.{
  LocalObjectBackend,
  ObjectStore,
  S3ObjectBackend,
  TextStore
}

/** Parsed and checked arguments of [[SubsetUploadMain]].
  *
  * @param textRoot
  *   the local `rag` role directory that the snapshot's `textKey`s resolve against (a
  *   [[LocalObjectBackend]] root's `rag/`; the Phase 8 run's `objects/rag`, configured as
  *   `vectorSubset.serving.textLocalRoot`).
  * @param ledgerDir
  *   the local RunLedger folder (a [[FileDynamoBackend]] folder serving only RunLedger); required
  *   unless `dryRun`. The services never read RunLedger, so the upload records it locally.
  */
final case class SubsetUploadArgs(
    bucket: String,
    region: String,
    manifestKey: String,
    snapshotDir: Path,
    textRoot: Path,
    expectManifestSha256: String,
    ledgerDir: Option[Path],
    dryRun: Boolean
)

object SubsetUploadArgs:
  val Usage: String =
    """usage: SubsetUploadMain --bucket <RAG bucket> --region <AWS Region>
      |         --manifest-key <RAG-bucket key ending in /vector-subset-manifest.json>
      |         --snapshot-dir <local snapshot directory>
      |         --text-root <local rag directory holding texts/...>
      |         --expect-manifest-sha256 <64 hex>
      |         (--ledger-dir <local RunLedger folder> | --dry-run)""".stripMargin

  private val ValueFlags = Set(
    "--bucket",
    "--region",
    "--manifest-key",
    "--snapshot-dir",
    "--text-root",
    "--expect-manifest-sha256",
    "--ledger-dir"
  )
  private val BucketForm = "[a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9]".r
  private val RegionForm = "[a-z]{2}(-[a-z]+)+-[0-9]{1,2}".r
  private val Hex64 = "[0-9a-f]{64}".r

  /** Parses `args`; Left lists every problem (unknown, repeated, or missing flags, bad values,
    * missing directories). Reads only the file system (directory checks).
    */
  def parse(args: Seq[String]): Either[Vector[String], SubsetUploadArgs] =
    val errors = Vector.newBuilder[String]
    val values = scala.collection.mutable.LinkedHashMap.empty[String, String]
    var dryRun = false
    var i = 0
    while i < args.length do
      val a = args(i)
      if a == "--dry-run" then
        if dryRun then errors += "--dry-run is repeated"
        dryRun = true
        i += 1
      else if ValueFlags.contains(a) then
        if i + 1 >= args.length || args(i + 1).startsWith("--") then
          errors += s"$a needs a value"
          i += 1
        else
          if values.contains(a) then errors += s"$a is repeated"
          else values(a) = args(i + 1)
          i += 2
      else
        errors += s"unknown argument '$a'"
        i += 1

    def required(flag: String): Option[String] =
      values.get(flag).map(_.trim).filter(_.nonEmpty) match
        case None =>
          errors += s"$flag is required"
          None
        case some => some

    val bucket = required("--bucket").filter { b =>
      val ok = BucketForm.matches(b) && !b.contains("..")
      if !ok then errors += "--bucket is not a valid S3 bucket name"
      ok
    }
    val region = required("--region").filter { r =>
      val ok = RegionForm.matches(r)
      if !ok then errors += "--region is not an AWS Region name"
      ok
    }
    val manifestKey = required("--manifest-key").filter { k =>
      VectorSubsetSnapshot.prefixOf(k) match
        case Left(e) =>
          errors += s"--manifest-key: $e"
          false
        case Right(_) => true
    }
    def directory(flag: String): Option[Path] =
      required(flag).map(Paths.get(_)).filter { p =>
        val ok = Files.isDirectory(p)
        if !ok then errors += s"$flag is not a directory: $p"
        ok
      }
    val snapshotDir = directory("--snapshot-dir")
    val textRoot = directory("--text-root").filter { p =>
      val name = Option(p.toAbsolutePath.normalize.getFileName).map(_.toString)
      val ok = name.contains(TextStore.LocalRagDir)
      if !ok then
        errors += s"--text-root must be the '${TextStore.LocalRagDir}' directory of a local " +
          "object root (for example <embedding run>/objects/rag)"
      ok
    }
    val sha = required("--expect-manifest-sha256").filter { s =>
      val ok = Hex64.matches(s)
      if !ok then errors += "--expect-manifest-sha256 must be 64 lower-case hex characters"
      ok
    }
    val ledgerDir = values.get("--ledger-dir").map(_.trim).filter(_.nonEmpty).map(Paths.get(_))
    if !dryRun && ledgerDir.isEmpty then
      errors += "--ledger-dir is required unless --dry-run is given"
    ledgerDir.foreach { d =>
      if Files.exists(d) && !Files.isDirectory(d) then
        errors += s"--ledger-dir exists and is not a directory: $d"
    }

    val es = errors.result()
    if es.nonEmpty then Left(es)
    else
      Right(
        SubsetUploadArgs(
          bucket.get,
          region.get,
          manifestKey.get,
          snapshotDir.get,
          textRoot.get,
          sha.get,
          ledgerDir,
          dryRun
        )
      )

/** `SubsetUploadMain`: puts a vector-subset snapshot and the text objects of its vectors into the
  * RAG bucket through [[SubsetUploader]] (the only upload path), with the default AWS credential
  * chain.
  *
  * {{{
  * sbt "storage/runMain scholarchain.storage.vector.SubsetUploadMain --bucket <RAG bucket> \
  *   --region <Region> --manifest-key <key> --snapshot-dir <dir> --text-root <dir>/objects/rag \
  *   --expect-manifest-sha256 <hex> (--ledger-dir <dir> | --dry-run)"
  * }}}
  *
  * Refusals (exit 2, nothing put, no network call): a missing or malformed argument; a configured
  * `storage.ragBucket` or `storage.region` that differs from `--bucket` or `--region`; a snapshot
  * that fails any check of [[VectorSubsetSnapshot.read]] (including an embedding model version
  * other than the configured one); a manifest whose SHA-256 is not `--expect-manifest-sha256`; and
  * a manifest key whose `run=` or `run_id=` segment names another graph run than the manifest.
  *
  * `--dry-run` reads only local files: every check above, every local text (present, hash verified,
  * decodes, hash equals the vector's), and prints what would be put with counts and bytes. It never
  * builds an AWS client. Exit 1 when a local text fails its checks.
  *
  * The upload first runs the same local plan (exit 1, nothing put, when a local text fails), then
  * opens the local RunLedger folder and the S3 client and calls [[SubsetUploader.upload]] with two
  * text workers (at most [[SubsetUploader.MaxParallelPuts]] puts in flight). Identical objects are
  * skipped (content SHA-256); a different object at a key is a conflict and is never overwritten.
  * Transient S3 failures (throttling, 5xx, timeouts, lost connections) are retried with the
  * configured bounded backoff (`storage.retry`); the API call timeout is
  * `storage.apiCallTimeoutMs`. Exit 1 when any object or ledger row failed. Credentials are never
  * read or printed here.
  */
object SubsetUploadMain:

  /** What [[run]] needs from outside: configuration values and the target factory. */
  final case class Deps(
      expectations: String => SnapshotExpectations,
      configuredRagBucket: Option[String],
      configuredRegion: Option[String],
      retry: RetryPolicy,
      ledgerBatchSize: Int,
      openTarget: SubsetUploadArgs => Either[String, (ObjectStore, AutoCloseable)],
      now: () => Instant = () => Instant.now()
  )

  object Deps:
    def fromConfig(c: ScholarChainConfig): Deps =
      Deps(
        bucket =>
          SnapshotExpectations(
            c.embedding.embeddingModelVersion,
            c.embedding.dimension,
            c.storage.s3Vectors.indexes,
            Set(bucket) ++ c.storage.targets.ragBucket
          ),
        c.storage.targets.ragBucket,
        c.storage.targets.region,
        c.storage.retry,
        c.storage.dynamodb.batchSize,
        a =>
          S3ObjectBackend
            .ragStore(a.bucket, a.region, c.storage.apiCallTimeoutMs, c.storage.retry, c.emulator)
            .left
            .map(_.map(_.message).mkString("; "))
      )

  val ExitOk: Int = 0
  val ExitFailed: Int = 1
  val ExitRefused: Int = 2

  private val RunSegment = "(?:^|/)run(?:_id)?=([0-9a-f]{64})(?:/|$)".r

  private def problemsJson(ps: Vector[Problem]): ujson.Arr =
    ujson.Arr.from(
      ps.map(p =>
        ujson.Obj(
          "kind" -> p.kind,
          "ref" -> p.ref,
          "reasons" -> ujson.Arr.from(p.reasons.map(ujson.Str(_)))
        )
      )
    )

  private def category(r: WriteReport, bytesWritten: Long, bytesTotal: Long): ujson.Obj =
    ujson.Obj(
      "put" -> r.written.toDouble,
      "skippedIdentical" -> r.unchanged.toDouble,
      "failed" -> r.failureCount.toDouble,
      "conflicts" -> r.conflicts.toDouble,
      "rejected" -> r.rejected.toDouble,
      "errors" -> r.failed.toDouble,
      "bytesWritten" -> bytesWritten.toDouble,
      "bytesTotal" -> bytesTotal.toDouble,
      "problems" -> problemsJson(r.problems)
    )

  private def planJson(a: SubsetUploadArgs, p: SubsetUploadPlan): ujson.Obj =
    ujson.Obj(
      "mode" -> "dry-run",
      "networkCalls" -> 0,
      "bucket" -> a.bucket,
      "region" -> a.region,
      "manifestKey" -> p.manifestKey,
      "manifestSha256" -> p.manifestSha256,
      "runId" -> p.runId,
      "graphRunId" -> p.graphRunId,
      "embeddingModelVersion" -> p.embeddingModelVersion,
      "snapshotFiles" -> ujson.Obj(
        "wouldPut" -> p.snapshotFiles.size,
        "bytes" -> p.snapshotBytes.toDouble,
        "objects" -> ujson.Arr.from(
          p.snapshotFiles.map((k, n) => ujson.Obj("key" -> k, "bytes" -> n.toDouble))
        )
      ),
      "texts" -> ujson.Obj(
        "wouldPut" -> p.texts.size,
        "bytes" -> p.textBytes.toDouble,
        "failedLocalChecks" -> p.textProblems.failureCount.toDouble,
        "sampleKeys" -> ujson.Arr.from(p.texts.take(3).map(t => ujson.Str(t._1))),
        "problems" -> problemsJson(p.textProblems.problems)
      )
    )

  /** Opens the local RunLedger folder: reopened when it exists, created otherwise. */
  private def openLedger(dir: Path): Either[String, FileDynamoBackend] =
    val tables = Set(DynamoTable.RUN_LEDGER)
    if Files.isDirectory(dir) then FileDynamoBackend.open(dir, tables)
    else FileDynamoBackend.create(dir, tables)

  /** Runs the uploader; returns the exit code. `out` receives the JSON report, `err` messages. */
  def run(args: Seq[String], deps: Deps, out: String => Unit, err: String => Unit): Int =
    def refuse(msgs: Vector[String]): Int =
      msgs.foreach(m => err(s"refused: $m"))
      ExitRefused
    SubsetUploadArgs.parse(args) match
      case Left(es) =>
        val code = refuse(es)
        err(SubsetUploadArgs.Usage)
        code
      case Right(a) =>
        val mismatches = Vector(
          deps.configuredRagBucket
            .filter(_ != a.bucket)
            .map(_ => "the configured storage.ragBucket (SCHOLARCHAIN_RAG_BUCKET) is not --bucket"),
          deps.configuredRegion
            .filter(_ != a.region)
            .map(_ => "the configured storage.region (AWS_REGION) is not --region")
        ).flatten
        if mismatches.nonEmpty then refuse(mismatches)
        else
          val expect = deps.expectations(a.bucket)
          val textSource =
            LocalObjectBackend.store(a.textRoot.toAbsolutePath.normalize.getParent, deps.retry)._1
          val planned = SubsetUploader
            .plan(a.snapshotDir, expect, a.manifestKey, textSource, Some(a.expectManifestSha256))
            .flatMap { p =>
              RunSegment.findFirstMatchIn(a.manifestKey).map(_.group(1)) match
                case Some(hex) if "sc:run:" + hex != p.graphRunId =>
                  Left(
                    s"the manifest key names run $hex, the snapshot's graph run is " +
                      s"${p.graphRunId}; refused"
                  )
                case _ => Right(p)
            }
          planned match
            case Left(e)              => refuse(Vector(e))
            case Right(p) if a.dryRun =>
              out(ujson.write(planJson(a, p), indent = 2))
              if p.textProblems.failureCount > 0 then ExitFailed else ExitOk
            case Right(p) if p.textProblems.failureCount > 0 =>
              out(ujson.write(planJson(a, p), indent = 2))
              err(
                s"${p.textProblems.failureCount} local texts fail their checks; nothing was put"
              )
              ExitFailed
            case Right(_) => upload(a, expect, textSource, deps, out, err)

  private def upload(
      a: SubsetUploadArgs,
      expect: SnapshotExpectations,
      textSource: ObjectStore,
      deps: Deps,
      out: String => Unit,
      err: String => Unit
  ): Int =
    openLedger(a.ledgerDir.get) match
      case Left(e)       => err(s"refused: RunLedger folder: $e"); ExitRefused
      case Right(ledger) =>
        try
          deps.openTarget(a) match
            case Left(e)                 => err(s"refused: S3 client: $e"); ExitRefused
            case Right((target, closer)) =>
              try
                val runLedger = KeyValueTable(
                  ledger,
                  ItemCodecs.runLedger,
                  deps.ledgerBatchSize,
                  Retrier.system(deps.retry)
                )
                SubsetUploader.upload(
                  a.snapshotDir,
                  expect,
                  a.manifestKey,
                  target,
                  textSource,
                  runLedger,
                  deps.now,
                  Some(a.expectManifestSha256),
                  SubsetUploader.MaxParallelPuts
                ) match
                  case Left(e)  => err(s"refused: $e"); ExitRefused
                  case Right(r) =>
                    val code = if r.failureCount > 0 then ExitFailed else ExitOk
                    out(
                      ujson.write(
                        ujson.Obj(
                          "mode" -> "upload",
                          "bucket" -> a.bucket,
                          "region" -> a.region,
                          "manifestKey" -> r.manifestKey,
                          "runId" -> r.runId,
                          "snapshotFiles" -> category(
                            r.snapshotFiles,
                            r.snapshotBytesWritten,
                            r.snapshotBytesTotal
                          ),
                          "texts" -> category(r.texts, r.textBytesWritten, r.textBytesTotal),
                          "ledger" -> ujson.Obj(
                            "dir" -> ledger.folder.toString,
                            "written" -> r.ledger.written.toDouble,
                            "updated" -> r.ledger.updated.toDouble,
                            "unchanged" -> r.ledger.unchanged.toDouble,
                            "failed" -> r.ledger.failureCount.toDouble,
                            "problems" -> problemsJson(r.ledger.problems)
                          ),
                          "retries" -> target.retries.toDouble,
                          "exitCode" -> code
                        ),
                        indent = 2
                      )
                    )
                    if code != ExitOk then
                      err(s"${r.failureCount} objects or ledger rows failed; see the report")
                    code
              catch
                case NonFatal(e) =>
                  err(s"failed: ${e.getClass.getSimpleName}: ${e.getMessage}"); ExitFailed
              finally closer.close()
        finally ledger.close()

  def main(args: Array[String]): Unit =
    val code = ConfigLoader.load(sys.env, Paths.get("").toAbsolutePath) match
      case Left(es) =>
        es.foreach(e => Console.err.println(s"refused: configuration: ${e.message}"))
        ExitRefused
      case Right(c) =>
        run(args.toVector, Deps.fromConfig(c), println(_), Console.err.println(_))
    if code != ExitOk then sys.exit(code)
