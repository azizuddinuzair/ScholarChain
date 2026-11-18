package scholarchain.core.storage

import java.nio.charset.StandardCharsets

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.LoadTarget
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** The bucket a key belongs to. Bucket names are never in code or committed files: they come from
  * the environment-only configuration (`scholarchain.storage.*Bucket`).
  */
enum BucketRole:
  case RAW, CURATED, GRAPH, RAG

/** An object key in the bucket of `role`. */
final case class S3Location(role: BucketRole, key: String):
  def uri(bucket: String): String = s"s3://$bucket/$key"

/** Curated tables of the spec's curated layout, with their partition kind. */
enum CuratedTable(val prefix: String, val policyPartitioned: Boolean):
  case WORKS extends CuratedTable("works", false)
  case AUTHOR_MENTIONS extends CuratedTable("author-mentions", false)
  case RESEARCHERS extends CuratedTable("researchers", false)
  case AUTHORSHIP extends CuratedTable("authorship", false)
  case COAUTHOR_PAIR_CANDIDATES extends CuratedTable("coauthor-pair-candidates", false)
  case MATCH_DECISIONS extends CuratedTable("match-decisions", true)

/** Ordinary S3 key layout (s3-layout-v1), following the spec's curated and graph layouts.
  *
  * Rules:
  *   - Every key of derived data carries its run as `run_id=<64 hex>` (the hex of the `sc:run:` run
  *     ID). Raw inputs have no run: their keys carry the dataset snapshot date instead.
  *   - Keys use only `A-Z a-z 0-9 ! - _ . * ' ( ) = /`, never start with `/`, never contain an
  *     empty, `.`, or `..` segment, and are at most 1,024 bytes of UTF-8 (the S3 key limit).
  *
  * Layout by bucket:
  *   - RAW: `<dataset>/snapshot_date=<YYYY-MM-DD>/<file>`.
  *   - CURATED: `<table>/snapshot=<snapshot>/run_id=<hex>/` or, for match decisions,
  *     `match-decisions/policy=<policy>/run_id=<hex>/`; `reports/run_id=<hex>/<name>` and
  *     `logs/run_id=<hex>/<name>`.
  *   - GRAPH: graph table files at `<table path>/[window=<id>/]run_id=<hex>/<file>`, where the
  *     table path (for example `nodes/type=researcher`, `metrics/type=researcher`, `path-evidence`)
  *     and the window partition are exactly those in the graph run's load manifest (local layout
  *     `run=<hex>/<table path>/[window=<id>/]<file>`; the window partition moves before `run_id`,
  *     as in the spec); manifests at `manifests/run_id=<hex>/graph-run-manifest.json` and
  *     `manifests/run_id=<hex>/load-manifests/<target>.json`; Phase 7 load files at
  *     `load-files/run_id=<hex>/<path under the local run=<hex>/ directory>` (so the Neptune node
  *     and relationship load sources are `load-files/run_id=<hex>/neptune/nodes/` and
  *     `load-files/run_id=<hex>/neptune/edges/`).
  *   - RAG: semantic texts at `texts/<index name>/run_id=<hex>/<sha256 hex of the text>.json`
  *     (content-addressed; vector metadata holds this URI, never the text).
  */
object S3Layout:
  val Version: String = StorageContractVersions.S3Layout
  val MaxKeyBytes: Int = 1024

  private val SafeKey = "[A-Za-z0-9!_.*'()=/\\-]+".r
  private val Segment = "[A-Za-z0-9!_.*'()=\\-]+".r
  private val DatasetForm = "[a-z][a-z0-9\\-]*".r
  private val DateForm = "[0-9]{4}-[0-9]{2}-[0-9]{2}".r
  private val PartitionValue = "[A-Za-z0-9._\\-]+".r

  /** Checks one key against the layout rules. */
  def validateKey(key: String): Vector[ValidationError] =
    if key == null || key.isEmpty then Vector(BlankField("key"))
    else
      val segments = key.split("/", -1).toVector
      // A trailing '/' (a prefix) leaves one empty last segment; every other segment is non-empty.
      val inner = if key.endsWith("/") then segments.dropRight(1) else segments
      Vector(
        Option.when(!SafeKey.matches(key))(
          InvalidField("key", "must use only A-Z a-z 0-9 ! - _ . * ' ( ) = /")
        ),
        Option.when(key.startsWith("/"))(InvalidField("key", "must not start with '/'")),
        Option.when(inner.exists(s => s.isEmpty || s == "." || s == ".."))(
          InvalidField("key", "must not contain an empty, '.', or '..' segment")
        ),
        Option.when(key.getBytes(StandardCharsets.UTF_8).length > MaxKeyBytes)(
          InvalidField("key", s"must be at most $MaxKeyBytes bytes")
        )
      ).flatten

  private def checked(role: BucketRole, key: String): Either[Vector[ValidationError], S3Location] =
    val errors = validateKey(key)
    if errors.isEmpty then Right(S3Location(role, key)) else Left(errors)

  /** The 64-hex part of a run ID (`sc:run:<hex>`). */
  def runHex(runId: String): Either[Vector[ValidationError], String] =
    if runId != null && IdFormats.RunIdForm.matches(runId) then Right(runId.stripPrefix("sc:run:"))
    else Left(Vector(MalformedStableId("runId", String.valueOf(runId), "run ID")))

  def rawPrefix(
      dataset: String,
      snapshotDate: String
  ): Either[Vector[ValidationError], S3Location] =
    if dataset == null || !DatasetForm.matches(dataset) then
      Left(Vector(InvalidField("dataset", "must be lower-case letters, digits, and '-'")))
    else if snapshotDate == null || !DateForm.matches(snapshotDate) then
      Left(Vector(InvalidField("snapshotDate", "must be YYYY-MM-DD")))
    else checked(BucketRole.RAW, s"$dataset/snapshot_date=$snapshotDate/")

  /** `partition` is the snapshot label, or the policy version for match decisions. */
  def curatedPrefix(
      table: CuratedTable,
      partition: String,
      runId: String
  ): Either[Vector[ValidationError], S3Location] =
    if partition == null || !PartitionValue.matches(partition) then
      Left(Vector(InvalidField("partition", "must be letters, digits, '.', '_', and '-'")))
    else
      val kind = if table.policyPartitioned then "policy" else "snapshot"
      runHex(runId).flatMap(hex =>
        checked(BucketRole.CURATED, s"${table.prefix}/$kind=$partition/run_id=$hex/")
      )

  def reportKey(runId: String, name: String): Either[Vector[ValidationError], S3Location] =
    runHex(runId).flatMap(hex => nameKey(BucketRole.CURATED, s"reports/run_id=$hex", name))

  def logKey(runId: String, name: String): Either[Vector[ValidationError], S3Location] =
    runHex(runId).flatMap(hex => nameKey(BucketRole.CURATED, s"logs/run_id=$hex", name))

  private def nameKey(
      role: BucketRole,
      prefix: String,
      name: String
  ): Either[Vector[ValidationError], S3Location] =
    if name == null || !name.split("/", -1).forall(s => Segment.matches(s) && s != "." && s != "..")
    then Left(Vector(InvalidField("name", "must be a relative key with safe characters")))
    else checked(role, s"$prefix/$name")

  /** The graph-bucket key of one graph table file listed in a load manifest. `tablePath` and
    * `filePath` are the manifest's paths (`run=<hex>/<table path>` and a file under it).
    */
  def graphFileKey(
      tablePath: String,
      filePath: String
  ): Either[Vector[ValidationError], S3Location] =
    val RunDir = "run=([0-9a-f]{64})/(.+)".r
    tablePath match
      case RunDir(hex, table) if filePath != null && filePath.startsWith(tablePath + "/") =>
        val rest = filePath.substring(tablePath.length + 1)
        val (window, file) = rest.split("/", 2) match
          case Array(w, f) if w.startsWith("window=") => (Some(w), f)
          case _                                      => (None, rest)
        val windowPart = window.fold("")(_ + "/")
        checked(BucketRole.GRAPH, s"$table/${windowPart}run_id=$hex/$file")
      case RunDir(_, _) =>
        Left(Vector(InvalidField("filePath", "must lie under the table path")))
      case _ =>
        Left(Vector(InvalidField("tablePath", "must be run=<64 hex>/<table path>")))

  def graphRunManifestKey(graphRunId: String): Either[Vector[ValidationError], S3Location] =
    runHex(graphRunId).flatMap(hex =>
      checked(BucketRole.GRAPH, s"manifests/run_id=$hex/graph-run-manifest.json")
    )

  def loadManifestKey(
      graphRunId: String,
      target: LoadTarget
  ): Either[Vector[ValidationError], S3Location] =
    runHex(graphRunId).flatMap(hex =>
      checked(
        BucketRole.GRAPH,
        s"manifests/run_id=$hex/load-manifests/${target.toString.toLowerCase(java.util.Locale.ROOT)}.json"
      )
    )

  /** The graph-bucket key of one Phase 7 load file. `relativePath` is the path relative to the load
    * output root, as listed in `load-files-manifest.json` (it starts with `run=<hex>/`).
    */
  def loadFileKey(relativePath: String): Either[Vector[ValidationError], S3Location] =
    val RunFile = "run=([0-9a-f]{64})/(.+)".r
    relativePath match
      case RunFile(hex, rest) => checked(BucketRole.GRAPH, s"load-files/run_id=$hex/$rest")
      case _                  =>
        Left(Vector(InvalidField("relativePath", "must be run=<64 hex>/<path>")))

  /** Source prefix of the Neptune node load job. */
  def neptuneNodesPrefix(graphRunId: String): Either[Vector[ValidationError], S3Location] =
    runHex(graphRunId).flatMap(hex =>
      checked(BucketRole.GRAPH, s"load-files/run_id=$hex/${LoadFilesLayout.NeptuneNodesDir}/")
    )

  /** Source prefix of the Neptune relationship load job (runs after the node job). */
  def neptuneEdgesPrefix(graphRunId: String): Either[Vector[ValidationError], S3Location] =
    runHex(graphRunId).flatMap(hex =>
      checked(BucketRole.GRAPH, s"load-files/run_id=$hex/${LoadFilesLayout.NeptuneEdgesDir}/")
    )

  /** The RAG-bucket key of one semantic text (content-addressed by its text hash). */
  def semanticTextKey(
      indexName: String,
      runId: String,
      textHash: String
  ): Either[Vector[ValidationError], S3Location] =
    if indexName == null || !VectorMetadataContract.IndexNameForm.matches(indexName) then
      Left(Vector(InvalidField("indexName", "must be an S3 Vectors index name")))
    else if textHash == null || !IdFormats.TextHashForm.matches(textHash) then
      Left(Vector(MalformedStableId("textHash", String.valueOf(textHash), "text hash")))
    else
      runHex(runId).flatMap(hex =>
        checked(
          BucketRole.RAG,
          s"texts/$indexName/run_id=$hex/${textHash.stripPrefix("sha256:")}.json"
        )
      )

/** Local Phase 7 load-file layout (s3-layout-v1), under `scholarchain.load.outputRoot`:
  *
  * {{{
  * run=<graph run hex>/
  *   neptune/nodes/<Label>/part-*.csv        one directory per NeptuneLabel
  *   neptune/edges/<TYPE>/part-*.csv         one directory per NeptuneRelType
  *   dynamodb/EntityLinkCache.jsonl          one DynamoDB JSON item per line
  *   load-files-manifest.json                LoadFilesManifest (load-files-manifest-v1)
  * }}}
  *
  * The run directory is never inside the graph run directory, and a writer fails when it exists.
  */
object LoadFilesLayout:
  val NeptuneNodesDir: String = "neptune/nodes"
  val NeptuneEdgesDir: String = "neptune/edges"
  val EntityLinkCacheFile: String = "dynamodb/EntityLinkCache.jsonl"
  val ManifestFile: String = "load-files-manifest.json"

  def runDir(graphRunId: String): Either[Vector[ValidationError], String] =
    S3Layout.runHex(graphRunId).map(hex => s"run=$hex")

  def nodeDir(label: NeptuneLabel): String = s"$NeptuneNodesDir/$label"
  def edgeDir(t: NeptuneRelType): String = s"$NeptuneEdgesDir/$t"
