package scholarchain.spark

import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.sql.api.java.{UDF1, UDF3, UDF4}
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.ids.*
import scholarchain.core.model.{SourceType, TimeWindow}

/** Column builders shared by the graph jobs. */
object GraphColumns:

  /** Provenance of a derived graph record: one DBLP source reference whose `sourceRecordId` is the
    * record's key (a DBLP record key, or the stable ID of an aggregate such as a researcher or an
    * edge), the DBLP snapshot, the graph run ID, and the graph policy version.
    */
  def provenance(ctx: RunContext, sourceRecordId: Column, schemaVersion: String): Column =
    struct(
      array(
        struct(
          lit(SourceType.DBLP.toString).as("dataset"),
          sourceRecordId.as("sourceRecordId"),
          lit(ctx.dblpSnapshot).as("snapshot")
        )
      ).as("sources"),
      lit(ctx.graphRunId).as("runId"),
      lit(ctx.policyVersion).as("policyVersion"),
      lit(null).cast(StringType).as("modelVersion"),
      lit(null).cast(StringType).as("promptVersion"),
      lit(schemaVersion).as("schemaVersion")
    )

  /** Re-stamps an input record's provenance for the graph run: the input's source references are
    * kept; the run ID becomes the graph run ID and the policy the graph policy.
    */
  def restamp(ctx: RunContext, existing: Column, schemaVersion: String): Column =
    struct(
      existing.getField("sources").as("sources"),
      lit(ctx.graphRunId).as("runId"),
      lit(ctx.policyVersion).as("policyVersion"),
      lit(null).cast(StringType).as("modelVersion"),
      lit(null).cast(StringType).as("promptVersion"),
      lit(schemaVersion).as("schemaVersion")
    )

  /** The configured windows as a small DataFrame (`windowId`, `windowStartYear`, `windowEndYear`),
    * for broadcast joins on year.
    */
  def windows(spark: SparkSession, ws: Seq[WindowSpec]): DataFrame =
    val schema = StructType(
      Seq(
        StructField("windowId", StringType, nullable = false),
        StructField("windowStartYear", IntegerType, nullable = false),
        StructField("windowEndYear", IntegerType, nullable = false)
      )
    )
    val rows = ws.map(w => Row(w.windowId, w.startYear, w.endYear))
    spark.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)

  /** Window inclusion: a work belongs to a window when its year is in [start, end]. A null year
    * matches no window (SQL comparison with null is not true), so yearless works are excluded from
    * every window, including all-years.
    */
  def inWindow(year: Column): Column =
    year >= col("windowStartYear") && year <= col("windowEndYear")

  /** Window columns written on every windowed table: `windowId`, `windowStartYear`,
    * `windowEndYear`, and the partition column `window` (equal to `windowId`).
    */
  val windowCols: Seq[Column] =
    Seq(col("windowId"), col("windowStartYear"), col("windowEndYear"))

  val PartitionColumn: String = "window"

  /** Materializes a derived DataFrame that later steps reuse, with an eager reliable checkpoint to
    * the SparkContext checkpoint directory (the configured `checkpointDir`). This truncates the
    * lineage: a plan built from several reused intermediates then references the checkpoint instead
    * of repeating every upstream plan. (Plain `persist` keeps the full plan, and nesting persisted
    * plans makes plan strings grow exponentially; the fixture run ran out of heap while Spark named
    * such a cache.)
    */
  def materialize(df: DataFrame): DataFrame = df.checkpoint(eager = true)

  private def fail(what: String, e: scholarchain.core.validation.ValidationError): Nothing =
    throw new IllegalStateException(s"$what: ${e.toString}")

  /** `CoauthorEdgeId.of(a, b, TimeWindow(start, end), policy)`. */
  def coauthorEdgeId(policy: String): UserDefinedFunction =
    udf(
      new UDF4[String, String, Integer, Integer, String]:
        def call(a: String, b: String, start: Integer, end: Integer): String =
          CoauthorEdgeId.of(a, b, TimeWindow(start, end), policy).fold(fail("edgeId", _), identity)
      ,
      StringType
    )

  /** `ComponentId.of(TimeWindow(start, end), policy, smallestResearcherId)`. */
  def componentId(policy: String): UserDefinedFunction =
    udf(
      new UDF3[Integer, Integer, String, String]:
        def call(start: Integer, end: Integer, label: String): String =
          ComponentId
            .of(TimeWindow(start, end), policy, label)
            .fold(fail("componentId", _), identity)
      ,
      StringType
    )

  /** `CommunityId.of(TimeWindow(start, end), policy, labelResearcherId)`. */
  def communityId(policy: String): UserDefinedFunction =
    udf(
      new UDF3[Integer, Integer, String, String]:
        def call(start: Integer, end: Integer, label: String): String =
          CommunityId
            .of(TimeWindow(start, end), policy, label)
            .fold(fail("communityId", _), identity)
      ,
      StringType
    )

  /** Hex SHA-256 of `"<seed>:<id>"`: the seeded sampling order of researchers (benchmark random
    * pairs, distance-estimate sources). Sorting by it, then by ID, is a deterministic pseudo-random
    * permutation that any SHA-256 implementation reproduces.
    */
  def seededOrder(seed: Long, id: org.apache.spark.sql.Column): org.apache.spark.sql.Column =
    sha2(concat(lit(s"$seed:"), id), 256)

  /** `CanonicalResearcherId.of(identityVersion, names, orcids, openAlexIds, shared)`. */
  def canonicalResearcherId(identityVersion: String): UserDefinedFunction =
    udf(
      new UDF4[
        scala.collection.Seq[String],
        scala.collection.Seq[String],
        scala.collection.Seq[String],
        scala.collection.Seq[String],
        String
      ]:
        def call(
            names: scala.collection.Seq[String],
            orcids: scala.collection.Seq[String],
            openAlex: scala.collection.Seq[String],
            shared: scala.collection.Seq[String]
        ): String =
          def seq(xs: scala.collection.Seq[String]) = if xs == null then Seq.empty else xs.toSeq
          CanonicalResearcherId
            .of(identityVersion, seq(names), seq(orcids), seq(openAlex), seq(shared))
            .fold(fail("researcherId", _), identity)
      ,
      StringType
    )

  /** The normalized ORCID iD (valid check character) or null. */
  val validOrcid: UserDefinedFunction =
    udf(
      new UDF1[String, String]:
        def call(raw: String): String =
          if raw == null then null else Orcid.normalize(raw).fold(_ => null, identity)
      ,
      StringType
    )

  /** The bare OpenAlex author ID (`A<digits>`) or null. */
  val validOpenAlexAuthor: UserDefinedFunction =
    udf(
      new UDF1[String, String]:
        def call(raw: String): String =
          if raw == null then null
          else ResearcherId.fromOpenAlex(raw).fold(_ => null, _.stripPrefix("openalex:"))
      ,
      StringType
    )

  /** Whether a string is a namespaced entity ID (`IdFormats.isEntityId`). */
  val isEntityId: UserDefinedFunction =
    udf(
      new UDF1[String, java.lang.Boolean]:
        def call(raw: String): java.lang.Boolean = raw != null && IdFormats.isEntityId(raw)
      ,
      BooleanType
    )
