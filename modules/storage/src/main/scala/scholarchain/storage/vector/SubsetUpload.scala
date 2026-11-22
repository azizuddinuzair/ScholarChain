package scholarchain.storage.vector

import java.nio.file.{Files, Path}
import java.time.Instant

import scala.util.control.NonFatal

import scholarchain.core.ids.TextHash
import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.{
  BucketRole,
  LedgerEntryKey,
  LedgerStatus,
  RunLedgerItem,
  S3Location,
  VectorMetadataV2,
  VectorMetadataV2Contract,
  VectorSubsetContract
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.{WriteOutcome, WriteReport}
import scholarchain.storage.embedding.SemanticTextObject
import scholarchain.storage.keyvalue.KeyValueTable
import scholarchain.storage.objectstore.{ObjectProvenance, ObjectStore, PutResult}

/** Counts of one subset upload. Bytes are exact: `...BytesWritten` counts objects written in this
  * run, `...BytesTotal` every object of the subset (written or already present).
  */
final case class SubsetUploadReport(
    runId: String,
    manifestKey: String,
    snapshotFiles: WriteReport,
    snapshotBytesWritten: Long,
    snapshotBytesTotal: Long,
    texts: WriteReport,
    textBytesWritten: Long,
    textBytesTotal: Long,
    ledger: WriteReport
):
  def failureCount: Long = snapshotFiles.failureCount + texts.failureCount + ledger.failureCount

/** The subset uploader (the Phase 8b path under the in-process baseline; it runs in the AWS window,
  * not in Phase 9). It puts the snapshot files and the text objects of the subset's vectors into
  * the RAG bucket of `target` (the bucket comes from the store's configuration):
  *
  *   - Snapshot files go under the prefix of the configured manifest key
  *     (`vectorSubset.serving.s3ManifestKey`), index files first and the manifest last (the commit
  *     point; it is not put when any index file failed).
  *   - Each text goes under its v2 `textKey`. An object whose recorded SHA-256 already equals the
  *     local one is skipped without reading it (Unchanged); a different object at the key is a
  *     Conflict and is never overwritten. Every text is decoded and its hash checked against the
  *     vector's `textHash` before it is put.
  *   - Every object carries provenance (graph run, contract version, source) and its SHA-256.
  *   - The counts and bytes go to RunLedger under the subset run ID `sc:run:<manifest SHA-256>`:
  *     `step#001` (the upload, with its counts and bytes) and `load#s3`.
  *
  * The snapshot is loaded with every check of [[VectorSubsetSnapshot.read]] first. Nothing is
  * deleted. Only idempotent operations are retried (by the object store).
  */
object SubsetUploader:
  val Source: String = "vector-subset"

  def upload(
      snapshotDir: Path,
      expect: SnapshotExpectations,
      manifestKey: String,
      target: ObjectStore,
      textSource: ObjectStore,
      runLedger: KeyValueTable[RunLedgerItem],
      now: () => Instant = () => Instant.now()
  ): Either[String, SubsetUploadReport] =
    for
      prefix <- VectorSubsetSnapshot.prefixOf(manifestKey)
      snap <- VectorSubsetSnapshot.readLocal(snapshotDir, expect)
    yield
      val m = snap.manifest
      val runId = "sc:run:" + snap.manifestSha256
      val prov = ObjectProvenance(
        m.graphRunId,
        SchemaVersions.VectorSubset,
        s"$Source/selection=${m.selectionConfigHash.stripPrefix("sha256:")}"
      )
      def outcome(r: PutResult): WriteOutcome = r match
        case PutResult.Written(_)   => WriteOutcome.Written
        case PutResult.Unchanged(_) => WriteOutcome.Unchanged
        case PutResult.Conflict(e)  =>
          WriteOutcome.Conflict(s"a different object is stored (sha256 ${e.getOrElse("unknown")})")
        case PutResult.Rejected(rs) => WriteOutcome.Rejected(rs)
        case PutResult.Failed(e)    => WriteOutcome.Failed(e)

      // ---- snapshot files ----
      val root = snapshotDir.toAbsolutePath.normalize
      val indexFiles = m.indexes.flatMap(ix => Vector(ix.vectorsFile.path, ix.metadataFile.path))
      def putFile(rel: String, key: String): (WriteOutcome, Long) =
        try
          val bytes = Files.readAllBytes(root.resolve(rel))
          (outcome(target.put(S3Location(BucketRole.RAG, key), bytes, prov)), bytes.length.toLong)
        catch case NonFatal(e) => (WriteOutcome.Failed(s"$rel: ${e.getMessage}"), 0L)
      val (fileRep, fileWritten, fileTotal) =
        indexFiles.foldLeft((WriteReport.empty, 0L, 0L)) { case ((rep, w, t), rel) =>
          val (o, n) = putFile(rel, prefix + rel)
          (rep.record(o, rel), if o == WriteOutcome.Written then w + n else w, t + n)
        }
      val (snapRep, snapWritten, snapTotal) =
        if fileRep.failureCount > 0 then
          (
            fileRep.record(
              WriteOutcome.Rejected(Vector("an index file was not stored; manifest not put")),
              VectorSubsetContract.ManifestFileName
            ),
            fileWritten,
            fileTotal
          )
        else
          val (o, n) = putFile(VectorSubsetContract.ManifestFileName, manifestKey)
          (
            fileRep.record(o, VectorSubsetContract.ManifestFileName),
            if o == WriteOutcome.Written then fileWritten + n else fileWritten,
            fileTotal + n
          )

      // ---- texts ----
      val textRefs = snap.indexes.values.toVector
        .flatMap(_.metadata)
        .map(md => md.textKey -> md.textHash)
        .distinct
        .sortBy(_._1)
      val (textRep, textWritten, textTotal) =
        textRefs.foldLeft((WriteReport.empty, 0L, 0L)) { case ((rep, w, t), (key, hash)) =>
          val (o, n, wrote) = putText(key, hash, target, textSource)
          (rep.record(o, key), if wrote then w + n else w, t + n)
        }

      // ---- RunLedger ----
      val at = now().toString
      val all = snapRep ++ textRep
      val status = if all.failureCount == 0 then LedgerStatus.SUCCEEDED else LedgerStatus.FAILED
      val detail = ujson.Obj(
        "step" -> "vector-subset-upload",
        "manifestKey" -> manifestKey,
        "manifestSha256" -> snap.manifestSha256,
        "graphRunId" -> m.graphRunId,
        "totalVectors" -> m.totalVectors.toDouble,
        "snapshotFiles" -> snapRep.toJson,
        "snapshotBytesWritten" -> snapWritten.toDouble,
        "snapshotBytesTotal" -> snapTotal.toDouble,
        "textObjects" -> textRep.toJson,
        "textBytesWritten" -> textWritten.toDouble,
        "textBytesTotal" -> textTotal.toDouble
      )
      val rows = Vector(
        RunLedgerItem(
          runId,
          LedgerEntryKey.Step(1),
          status,
          ujson.write(detail),
          Some(all.written + all.unchanged),
          all.retries + target.retries,
          all.failureCount,
          at
        ),
        RunLedgerItem(
          runId,
          LedgerEntryKey.Load(LoadTarget.S3),
          status,
          ujson.write(
            ujson.Obj.from(
              all.toJson.value ++ Seq(
                "bytesWritten" -> ujson.Num((snapWritten + textWritten).toDouble),
                "bytesTotal" -> ujson.Num((snapTotal + textTotal).toDouble)
              )
            )
          ),
          Some(all.written + all.unchanged),
          target.retries,
          all.failureCount,
          at
        )
      )
      val ledger = runLedger.putAll(rows, r => s"${r.runId}/${r.entryKey.render}")
      SubsetUploadReport(
        runId,
        manifestKey,
        snapRep,
        snapWritten,
        snapTotal,
        textRep,
        textWritten,
        textTotal,
        ledger
      )

  /** One text: skip when the target already records the same SHA-256; otherwise read the local
    * object (hash-verified), check it decodes to a text whose hash is the vector's, and put it with
    * the local provenance. Returns the outcome, the object's size, and whether it was written.
    */
  private def putText(
      key: String,
      textHash: String,
      target: ObjectStore,
      source: ObjectStore
  ): (WriteOutcome, Long, Boolean) =
    val loc = S3Location(BucketRole.RAG, key)
    (source.head(loc), target.head(loc)) match
      case (Left(e), _)     => (WriteOutcome.Failed(s"local head: $e"), 0L, false)
      case (Right(None), _) =>
        (WriteOutcome.Rejected(Vector("the local text is missing")), 0L, false)
      case (_, Left(e)) => (WriteOutcome.Failed(s"target head: $e"), 0L, false)
      case (Right(Some(local)), Right(Some(stored))) if stored.sha256 == local.sha256 =>
        (WriteOutcome.Unchanged, local.size, false)
      case (Right(Some(_)), Right(_)) =>
        source.get(loc) match
          case Left(e)     => (WriteOutcome.Failed(s"local read: $e"), 0L, false)
          case Right(None) => (WriteOutcome.Rejected(Vector("the local text vanished")), 0L, false)
          case Right(Some(o)) =>
            val bytes = o.byteArray
            SemanticTextObject.decode(bytes) match
              case Left(e) => (WriteOutcome.Rejected(Vector(e)), bytes.length.toLong, false)
              case Right(t) if TextHash.of(t) != textHash =>
                (
                  WriteOutcome.Rejected(Vector("the text's SHA-256 differs from the vector's")),
                  bytes.length.toLong,
                  false
                )
              case Right(_) =>
                target.put(loc, bytes, o.provenance) match
                  case PutResult.Written(_)   => (WriteOutcome.Written, bytes.length.toLong, true)
                  case PutResult.Unchanged(_) =>
                    (WriteOutcome.Unchanged, bytes.length.toLong, false)
                  case PutResult.Conflict(e) =>
                    (
                      WriteOutcome.Conflict(
                        s"a different object is stored (sha256 ${e.getOrElse("unknown")})"
                      ),
                      bytes.length.toLong,
                      false
                    )
                  case PutResult.Rejected(rs) =>
                    (WriteOutcome.Rejected(rs), bytes.length.toLong, false)
                  case PutResult.Failed(e) => (WriteOutcome.Failed(e), bytes.length.toLong, false)

/** The Phase 8b S3 Vectors upload path with the v1-to-v2 conversion (requirement 2 of step 3a).
  *
  * A check pass reads the metadata of every vector of the local index and converts it with
  * `VectorMetadataV2Contract.convertAll(metadata, ragBucket)`: a missing bucket configuration, a
  * bucket other than the configured RAG bucket, or a mix of buckets refuses the whole upload before
  * any write. Then the vectors are read in groups of at most [[VectorStore.MaxGetKeys]] and put as
  * v2 records (same keys, same data) with [[CheckedVectorStore.putAllV2]]: identical re-puts are
  * Unchanged, a key holding anything else is a Conflict, and failures are counted. Tested against
  * the in-memory S3 Vectors fake only; it runs in the AWS window.
  */
object VectorUploadV2:

  /** Converts `records` (one batch for the bucket rule) and puts them; a refused conversion rejects
    * every record and writes nothing.
    */
  def convertAndPut(
      target: CheckedVectorStore,
      index: String,
      records: Vector[VectorRecord],
      ragBucket: Option[String]
  ): WriteReport =
    convert(records.map(_.metadata), ragBucket) match
      case Left(reason) =>
        records.foldLeft(WriteReport.empty)((r, v) =>
          r.record(WriteOutcome.Rejected(Vector(reason)), v.key)
        )
      case Right(v2) =>
        target.putAllV2(
          index,
          records.zip(v2).map((r, m) => VectorRecordV2(r.key, r.data, m))
        )

  private def convert(
      v1: Vector[scholarchain.core.storage.VectorMetadata],
      ragBucket: Option[String]
  ): Either[String, Vector[VectorMetadataV2]] =
    VectorMetadataV2Contract
      .convertAll(v1, ragBucket.orNull)
      .left
      .map(es => "v1-to-v2 conversion refused: " + es.take(20).map(_.message).mkString("; "))

  /** Uploads every vector of local index `index` (a check pass first, then the writes). */
  def uploadIndex(
      source: CheckedVectorStore,
      sourceKeys: Vector[String],
      target: CheckedVectorStore,
      index: String,
      ragBucket: Option[String]
  ): Either[String, WriteReport] =
    val groups = sourceKeys.grouped(VectorStore.MaxGetKeys).toVector
    val checked = groups.foldLeft[Either[String, Long]](Right(0L)) { (acc, ks) =>
      acc.flatMap(n =>
        source
          .getMetadata(index, ks)
          .flatMap(found =>
            if found.size != ks.size then Left(s"$index: ${ks.size - found.size} keys are missing")
            else convert(ks.map(found), ragBucket).map(_ => n + ks.size)
          )
      )
    }
    checked.flatMap { _ =>
      groups.foldLeft[Either[String, WriteReport]](Right(WriteReport.empty)) { (acc, ks) =>
        acc.flatMap(rep =>
          source.getVectors(index, ks).map(rs => rep ++ convertAndPut(target, index, rs, ragBucket))
        )
      }
    }
