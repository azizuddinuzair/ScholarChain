package scholarchain.storage.load

import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.{LoadFilesManifest, S3Layout, StorageContractVersions}
import scholarchain.storage.{Digests, WriteOutcome, WriteReport}
import scholarchain.storage.objectstore.{ObjectProvenance, ObjectStore, PutResult}

/** Uploads one run's load files to the graph bucket at `load-files/run_id=<hex>/<path>`
  * (s3-layout-v1), so the Neptune load sources are exactly the manifest's files.
  *
  * Every file is checked against its manifest entry (SHA-256 and size) before upload; a file that
  * differs is rejected and not uploaded. Uploads go through [[ObjectStore.put]]: content-hash
  * idempotent (a rerun reports Unchanged), never overwriting a different object (Conflict), with
  * provenance (graph run ID, contract version, source) on every object. Nothing is deleted.
  */
object LoadFileUploader:
  val Source: String = "spark:load-files"

  def upload(loadRoot: Path, manifest: LoadFilesManifest, objects: ObjectStore): WriteReport =
    val errors = LoadFilesManifest.validate(manifest)
    if errors.nonEmpty then
      WriteReport.empty.record(WriteOutcome.Rejected(errors.map(_.message)), "load-files-manifest")
    else
      val root = loadRoot.toAbsolutePath.normalize
      manifest.files.foldLeft(WriteReport.empty) { (rep, e) =>
        val file = root.resolve(e.path).normalize
        val schema = e.target match
          case LoadTarget.NEPTUNE => StorageContractVersions.NeptuneLoad
          case _                  => StorageContractVersions.DynamoDbItems
        if !file.startsWith(root) || !Files.isRegularFile(file) then
          rep.record(WriteOutcome.Rejected(Vector("file is missing")), e.path)
        else
          val (sha, bytes) = Digests.fileSha256Hex(file)
          if sha != e.sha256 || bytes != e.bytes then
            rep.record(
              WriteOutcome.Rejected(Vector("file differs from its manifest entry")),
              e.path
            )
          else
            S3Layout.loadFileKey(e.path) match
              case Left(es)        => rep.record(WriteOutcome.Rejected(es.map(_.message)), e.path)
              case Right(location) =>
                val data =
                  try Right(Files.readAllBytes(file))
                  catch case NonFatal(x) => Left(x.getMessage)
                data match
                  case Left(err) => rep.record(WriteOutcome.Failed(err), e.path)
                  case Right(b) if Digests.sha256Hex(b) != e.sha256 =>
                    rep.record(WriteOutcome.Rejected(Vector("file changed while reading")), e.path)
                  case Right(b) =>
                    objects.put(
                      location,
                      b,
                      ObjectProvenance(manifest.graphRunId, schema, Source)
                    ) match
                      case PutResult.Written(_)   => rep.record(WriteOutcome.Written, e.path)
                      case PutResult.Unchanged(_) => rep.record(WriteOutcome.Unchanged, e.path)
                      case PutResult.Conflict(existing) =>
                        rep.record(
                          WriteOutcome.Conflict(
                            s"a different object is stored (sha256 ${existing.getOrElse("unknown")})"
                          ),
                          e.path
                        )
                      case PutResult.Rejected(rs) => rep.record(WriteOutcome.Rejected(rs), e.path)
                      case PutResult.Failed(r)    => rep.record(WriteOutcome.Failed(r), e.path)
      }
