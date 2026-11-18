package scholarchain.storage.load

import java.io.BufferedReader
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant

import scala.util.control.NonFatal

import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.{Digests, Problem, WriteOutcome, WriteReport}
import scholarchain.storage.keyvalue.{KeyValueTable, KeyValueTables}

/** A load-files manifest read from disk with its own SHA-256 and size. */
final case class ManifestFile(manifest: LoadFilesManifest, sha256: String, bytes: Long)

object ManifestFile:
  /** Reads and validates `load-files-manifest.json` (load-files-manifest-v1). */
  def read(path: Path): Either[String, ManifestFile] =
    try
      val raw = Files.readAllBytes(path)
      Wire
        .decode[LoadFilesManifest](String(raw, StandardCharsets.UTF_8))
        .left
        .map(es => s"$path: ${es.map(_.message).mkString("; ")}")
        .map(m => ManifestFile(m, Digests.sha256Hex(raw), raw.length.toLong))
    catch case NonFatal(e) => Left(s"$path: ${e.getMessage}")

/** Result of loading one JSONL file.
  *
  * @param lines
  *   non-empty data lines read.
  * @param write
  *   write counts; parse rejections are included in `write.rejected`.
  * @param rowCountMatches
  *   the number of lines equals the manifest's row count.
  */
final case class JsonlLoadReport(
    path: String,
    lines: Long,
    write: WriteReport,
    rowCountMatches: Boolean
):
  def failureCount: Long = write.failureCount + (if rowCountMatches then 0 else 1)

/** Loads `dynamodb/EntityLinkCache.jsonl` (one DynamoDB JSON item per line, dynamodb-items-v1).
  *
  * Before writing, the file's SHA-256 and size must equal its manifest entry; otherwise nothing is
  * loaded. Lines are streamed: each line is parsed and validated by the core contract, and a line
  * that fails is rejected with its line number and reasons. A valid item must carry the manifest's
  * graph run ID. Valid items are written through [[KeyValueTable.putAll]] (bounded batches,
  * unprocessed-item retry, unchanged items skipped), so loading the same file twice writes nothing
  * the second time.
  */
object EntityLinkCacheLoader:

  def load(
      loadRoot: Path,
      entry: LoadFileEntry,
      graphRunId: String,
      table: KeyValueTable[EntityLinkCacheItem]
  ): Either[String, JsonlLoadReport] =
    if entry.target != LoadTarget.DYNAMODB || entry.element != DynamoTable.ENTITY_LINK_CACHE.logicalName
    then Left(s"${entry.path} is not an EntityLinkCache load file")
    else
      val file = loadRoot.resolve(entry.path).normalize
      if !file.startsWith(loadRoot.normalize) then Left(s"${entry.path} escapes the load root")
      else if !Files.isRegularFile(file) then Left(s"$file does not exist")
      else
        val (sha, bytes) = Digests.fileSha256Hex(file)
        if sha != entry.sha256 || bytes != entry.bytes then
          Left(s"$file differs from its manifest entry (SHA-256 or size); nothing was loaded")
        else Right(stream(file, entry, graphRunId, table))

  private def stream(
      file: Path,
      entry: LoadFileEntry,
      graphRunId: String,
      table: KeyValueTable[EntityLinkCacheItem]
  ): JsonlLoadReport =
    var parseReport = WriteReport.empty
    var lines = 0L
    val reader: BufferedReader = Files.newBufferedReader(file, StandardCharsets.UTF_8)
    try
      val items = Iterator
        .continually(reader.readLine())
        .takeWhile(_ != null)
        .zipWithIndex
        .flatMap { (line, i) =>
          val lineNo = i + 1
          if line.isEmpty then
            parseReport =
              parseReport.record(WriteOutcome.Rejected(Vector("blank line")), s"line $lineNo")
            None
          else
            lines += 1
            DynamoContract.parseItemLine(line).flatMap(EntityLinkCacheItem.fromItem) match
              case Left(es) =>
                parseReport =
                  parseReport.record(WriteOutcome.Rejected(es.map(_.message)), s"line $lineNo")
                None
              case Right(item) if item.graphRunId != graphRunId =>
                parseReport = parseReport.record(
                  WriteOutcome
                    .Rejected(Vector(s"graphRunId differs from the manifest's $graphRunId")),
                  s"line $lineNo"
                )
                None
              case Right(item) => Some(item)
        }
      val written = table.putAll(items, i => s"(${i.mentionId}, ${i.researcherId})")
      // The manifest-relative path, never the local absolute path (it is recorded in RunLedger).
      JsonlLoadReport(entry.path, lines, parseReport ++ written, lines == entry.rowCount)
    finally reader.close()

/** RunLedger and ArtifactRegistry rows built from a load-files manifest.
  *
  * Ledger rows are keyed by the source graph run ID (`runId` = the manifest's `graphRunId`):
  *   - `manifest` (IF_NOT_EXISTS): a reference to the load-files manifest (S3 URI and SHA-256) and
  *     its contract versions and file count;
  *   - `load#<store>` (UNCONDITIONAL): the result of loading one store.
  *
  * Artifact rows (IF_NOT_EXISTS): one LOAD_FILE row per listed file and one LOAD_FILES_MANIFEST row
  * for the manifest, each with its S3 URI in the graph bucket (s3-layout-v1 `load-files/` keys),
  * SHA-256, size, row count, contract version, and graph run ID.
  */
object ManifestRegistration:

  final case class Plan(manifestRow: RunLedgerItem, artifacts: Vector[ArtifactRegistryItem])

  final case class Report(manifestRow: WriteOutcome, artifacts: WriteReport):
    def failureCount: Long = artifacts.failureCount + (manifestRow match
      case WriteOutcome.Written | WriteOutcome.Unchanged | WriteOutcome.Updated => 0
      case _                                                                    => 1)

  private def contractVersion(target: LoadTarget): String = target match
    case LoadTarget.NEPTUNE => StorageContractVersions.NeptuneLoad
    case _                  => StorageContractVersions.DynamoDbItems

  def plan(
      mf: ManifestFile,
      graphBucket: String,
      recordedAt: Instant
  ): Either[Vector[String], Plan] =
    val m = mf.manifest
    def uri(path: String): Either[Vector[String], String] =
      S3Layout
        .loadFileKey(path)
        .left
        .map(_.map(_.message))
        .map(loc => s"s3://$graphBucket/${loc.key}")
    for
      runDir <- LoadFilesLayout.runDir(m.graphRunId).left.map(_.map(_.message))
      manifestPath = s"$runDir/${LoadFilesLayout.ManifestFile}"
      manifestUri <- uri(manifestPath)
      files <- m.files.foldLeft[Either[Vector[String], Vector[ArtifactRegistryItem]]](
        Right(Vector.empty)
      ) { (acc, f) =>
        for
          done <- acc
          u <- uri(f.path)
        yield done :+ ArtifactRegistryItem(
          ArtifactKind.LOAD_FILE,
          f.path,
          u,
          f.sha256,
          contractVersion(f.target),
          m.graphRunId,
          f.bytes,
          Some(f.rowCount)
        )
      }
      manifestArtifact = ArtifactRegistryItem(
        ArtifactKind.LOAD_FILES_MANIFEST,
        manifestPath,
        manifestUri,
        mf.sha256,
        SchemaVersions.LoadFilesManifest,
        m.graphRunId,
        mf.bytes,
        None
      )
      detail = ujson.Obj(
        "kind" -> "load-files-manifest",
        "s3Uri" -> manifestUri,
        "sha256" -> mf.sha256,
        "fileCount" -> m.files.size.toDouble,
        "contractVersions" -> ujson.Obj.from(
          m.contractVersions.toVector.sortBy(_._1).map((k, v) => k -> ujson.Str(v))
        )
      )
      row = RunLedgerItem(
        m.graphRunId,
        LedgerEntryKey.Manifest,
        LedgerStatus.RECORDED,
        ujson.write(detail),
        Some(m.files.size.toLong),
        0L,
        0L,
        recordedAt.toString
      )
      all = files :+ manifestArtifact
      errors = (RunLedgerItem.validate(row) ++ all.flatMap(ArtifactRegistryItem.validate))
        .map(_.message)
      _ <- if errors.isEmpty then Right(()) else Left(errors)
    yield Plan(row, all)

  def register(plan: Plan, tables: KeyValueTables): Report =
    val row = tables.runLedger.put(plan.manifestRow)
    val artifacts =
      tables.artifactRegistry.putAll(plan.artifacts, a => s"${a.artifactKind}/${a.artifactId}")
    Report(row, artifacts)

  /** The `load#<store>` ledger row of one finished load: SUCCEEDED when nothing failed. */
  def loadRow(
      graphRunId: String,
      store: LoadTarget,
      report: WriteReport,
      detail: ujson.Obj,
      recordedAt: Instant
  ): RunLedgerItem =
    val failures = report.failureCount
    val d = detail.value.clone()
    d("counts") = report.toJson
    d("problems") = ujson.Arr.from(report.problems.take(20).map { p =>
      ujson.Obj(
        "kind" -> p.kind,
        "ref" -> p.ref,
        "reasons" -> ujson.Arr.from(p.reasons.take(5).map(ujson.Str(_)))
      )
    })
    RunLedgerItem(
      graphRunId,
      LedgerEntryKey.Load(store),
      if failures == 0 then LedgerStatus.SUCCEEDED else LedgerStatus.FAILED,
      ujson.write(ujson.Obj.from(d)),
      Some(report.newWrites),
      report.retries,
      failures,
      recordedAt.toString
    )

/** Result of [[DynamoDbLoader.load]]. */
final case class DynamoDbLoadReport(
    graphRunId: String,
    registration: ManifestRegistration.Report,
    files: Vector[JsonlLoadReport],
    ledgerRow: WriteOutcome
):
  def failureCount: Long = registration.failureCount + files.map(_.failureCount).sum

/** Loads the DynamoDB part of one load-file export (`<loadRoot>/run=<hex>/`): registers the
  * manifest and its files (RunLedger manifest row, ArtifactRegistry rows), loads every
  * EntityLinkCache file the manifest lists, and records a `load#dynamodb` ledger row with the
  * counts. Idempotent: a second run over the same files writes no new items (the ledger row is
  * rewritten with the second run's counts).
  */
object DynamoDbLoader:

  def load(
      loadRoot: Path,
      graphRunId: String,
      tables: KeyValueTables,
      graphBucket: String,
      now: () => Instant
  ): Either[String, DynamoDbLoadReport] =
    for
      runDir <- LoadFilesLayout.runDir(graphRunId).left.map(_.map(_.message).mkString("; "))
      mf <- ManifestFile.read(loadRoot.resolve(runDir).resolve(LoadFilesLayout.ManifestFile))
      _ <-
        if mf.manifest.graphRunId == graphRunId then Right(())
        else Left(s"the manifest names graph run ${mf.manifest.graphRunId}, not $graphRunId")
      plan <- ManifestRegistration.plan(mf, graphBucket, now()).left.map(_.mkString("; "))
      registration = ManifestRegistration.register(plan, tables)
      entries = mf.manifest.files.filter(f =>
        f.target == LoadTarget.DYNAMODB && f.element == DynamoTable.ENTITY_LINK_CACHE.logicalName
      )
      files <- entries.foldLeft[Either[String, Vector[JsonlLoadReport]]](Right(Vector.empty)) {
        (acc, e) =>
          for
            done <- acc
            r <- EntityLinkCacheLoader.load(loadRoot, e, graphRunId, tables.entityLinkCache)
          yield done :+ r
      }
    yield
      val combined = files.foldLeft(registration.artifacts)(_ ++ _.write)
      val mismatched = files.filterNot(_.rowCountMatches).map(_.path)
      val withMismatch =
        if mismatched.isEmpty then combined
        else
          mismatched.foldLeft(combined)((r, p) =>
            r.record(WriteOutcome.Failed("line count differs from the manifest row count"), p)
          )
      val detail = ujson.Obj(
        "files" -> ujson.Arr.from(
          files.map(f =>
            ujson.Obj("path" -> f.path, "lines" -> f.lines.toDouble, "counts" -> f.write.toJson)
          )
        )
      )
      val row =
        ManifestRegistration.loadRow(graphRunId, LoadTarget.DYNAMODB, withMismatch, detail, now())
      DynamoDbLoadReport(graphRunId, registration, files, tables.runLedger.put(row))
