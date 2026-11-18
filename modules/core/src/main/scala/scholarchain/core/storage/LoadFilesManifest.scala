package scholarchain.core.storage

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.LoadTarget
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** One written load file.
  *
  * @param path
  *   relative to the load output root; starts with `run=<graph run hex>/` ([[LoadFilesLayout]]).
  * @param target
  *   store the file is loaded into: NEPTUNE or DYNAMODB.
  * @param element
  *   the Neptune label ([[NeptuneLabel]]) or relationship type ([[NeptuneRelType]]) for NEPTUNE, or
  *   the DynamoDB logical table name ([[DynamoTable]]) for DYNAMODB.
  * @param rowCount
  *   data records in the file (a CSV header line is not counted).
  * @param bytes
  *   file size in bytes.
  * @param sha256
  *   lowercase hex SHA-256 of the file bytes.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LoadFileEntry(
    path: String,
    target: LoadTarget,
    element: String,
    rowCount: Long,
    bytes: Long,
    sha256: String
) derives ReadWriter

/** Manifest of the Phase 7 load files exported from one graph run (load-files-manifest-v1). An
  * operational record like [[scholarchain.core.model.LoadManifest]]: no provenance; it names the
  * source `graphRunId` and the contract versions the files follow.
  *
  * @param contractVersions
  *   contract name -> version; must include `neptune-load` and `dynamodb-items` with the current
  *   versions ([[StorageContractVersions.all]]).
  * @param files
  *   every written file, paths distinct, each under `run=<hex of graphRunId>/`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LoadFilesManifest(
    schemaVersion: String,
    graphRunId: String,
    contractVersions: Map[String, String],
    files: Vector[LoadFileEntry]
) derives ReadWriter

object LoadFilesManifest:
  val RequiredContracts: Vector[String] = Vector("neptune-load", "dynamodb-items")

  private def elementOk(target: LoadTarget, element: String): Boolean = target match
    case LoadTarget.NEPTUNE =>
      NeptuneLabel.values.exists(_.toString == element) ||
      NeptuneRelType.values.exists(_.toString == element)
    case LoadTarget.DYNAMODB => DynamoTable.values.exists(_.logicalName == element)
    case _                   => false

  def validate(r: LoadFilesManifest): Vector[ValidationError] =
    val c = Checks("LoadFilesManifest")
    c.schema(r.schemaVersion, SchemaVersions.LoadFilesManifest)
    c.matches("graphRunId", r.graphRunId, "run ID", IdFormats.RunIdForm)
    val prefix = Option(r.graphRunId).map(id => s"run=${id.stripPrefix("sc:run:")}/").getOrElse("")
    if r.contractVersions == null then c.add(BlankField("contractVersions"))
    else
      RequiredContracts.foreach { name =>
        c.require(
          r.contractVersions.get(name) == StorageContractVersions.all.get(name),
          s"contractVersions.$name",
          s"must be ${StorageContractVersions.all(name)}"
        )
      }
    if r.files == null then c.add(BlankField("files"))
    else
      c.require(r.files.nonEmpty, "files", "must list at least one file")
      r.files.zipWithIndex.foreach { (f, i) =>
        val n = s"files[$i]"
        if f == null then c.add(BlankField(n))
        else
          val pathOk = f.path != null && f.path.startsWith(prefix) &&
            f.path.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..") &&
            f.path.forall(ch => ch > ' ' && ch != '\u007f' && ch != '\\')
          c.require(pathOk, s"$n.path", s"must be a relative path under $prefix")
          if f.target == null then c.add(BlankField(s"$n.target"))
          else
            c.require(
              elementOk(f.target, f.element),
              s"$n.element",
              "must be a Neptune label or relationship type (NEPTUNE) or a DynamoDB table " +
                "(DYNAMODB)"
            )
          c.require(f.rowCount >= 0, s"$n.rowCount", "must be >= 0")
          c.require(f.bytes >= 0, s"$n.bytes", "must be >= 0")
          c.matches(s"$n.sha256", f.sha256, "SHA-256 (64 lower-case hex)", IdFormats.Sha256Hex)
      }
      val paths = r.files.filter(_ != null).map(_.path)
      c.require(paths.distinct.size == paths.size, "files", "paths must be distinct")
    c.result

  given WireContract[LoadFilesManifest] =
    WireContract("LoadFilesManifest", SchemaVersions.LoadFilesManifest, false, validate)
