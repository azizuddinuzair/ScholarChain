package scholarchain.rag

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.util.HexFormat

import scholarchain.core.config.*
import scholarchain.core.model.*
import scholarchain.core.semantic.*
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

/** Fact-file rows built from the core stable-ID formats (every row passes its fact-file-v1 contract
  * when built), a small fact-file set on disk, and the versioned configuration.
  */
object RagFixtures:

  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("config"))
      )
      .getOrElse(throw IllegalStateException("repository root not found"))

  /** The variables the configuration requires; no storage target and no API key is set. */
  val MinimalEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "x",
    "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "y",
    "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "z"
  )

  lazy val config: ScholarChainConfig =
    ConfigLoader
      .load(MinimalEnv, repoRoot)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  def names: VectorIndexNames = config.storage.s3Vectors.indexes

  /** The versioned embedding section with the fake provider and a small dimension. */
  def fakeEmbedding(dim: Int = 16): EmbeddingConfig =
    config.embedding.copy(provider = EmbeddingProvider.FAKE, dimension = dim)

  val GraphRunId = "sc:run:f78720f646636bb16d2c0aec8e0b5d90f94e4effc54623dd5d6a99d4db995b5c"
  val GraphHex: String = GraphRunId.stripPrefix("sc:run:")
  val AllYears = "all-years"
  val AllWindow: TimeWindow = TimeWindow(1000, 9999)
  val Dated = "y2021-2025"
  val DatedWindow: TimeWindow = TimeWindow(2021, 2025)
  val Venue = "dblp-venue:conf/example"
  val Bucket = "scholarchain-local-rag"

  def sha(s: String): String =
    HexFormat
      .of()
      .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)))

  def rid(name: String): String = s"sc:researcher:sc-id-v1:${sha(name)}"
  def work(n: Int): String = f"doi:10.5555/scholarchain.test.$n%04d"
  def communityId(s: String): String = s"sc:community:${sha(s)}"
  def componentId(s: String): String = s"sc:component:${sha(s)}"

  def prov(id: String, schema: String, dataset: SourceType = SourceType.DBLP): Provenance =
    Provenance(
      Vector(SourceRef(dataset, id, "2026-11-01")),
      GraphRunId,
      Some("graph-v1"),
      None,
      None,
      schema
    )

  private def checked[T](row: T)(using c: WireContract[T]): T =
    Wire
      .encode(row)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), _ => row)

  def json[T](row: T)(using c: WireContract[T]): String =
    Wire
      .encode(row)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  val Resolved: ResearcherIdentityFacts =
    ResearcherIdentityFacts(MergeStatus.UNMERGED, MatchOutcome.ACCEPTED, 1, 1.0)

  def researcher(
      name: String,
      id: Option[String] = None,
      publications: Long = 3,
      coauthors: Vector[(String, Long)] = Vector(rid("Coauthor A") -> 2L, rid("Coauthor B") -> 1L),
      distinct: Option[Long] = None,
      average: Double = 2.3333333333333335,
      identity: ResearcherIdentityFacts = Resolved,
      windowId: String = AllYears,
      window: TimeWindow = AllWindow,
      externalIds: Vector[ExternalId] = Vector.empty,
      venues: Vector[RefCount] = Vector(RefCount(Venue, 2)),
      works: Vector[String] = Vector(work(1), work(2))
  ): ResearcherFactRow =
    val r = id.getOrElse(rid(name))
    val sorted = coauthors.sortBy((i, c) => (-c, i)).map((i, c) => CoauthorCount(i, c))
    val d = distinct.getOrElse(coauthors.size.toLong)
    val fact = ResearcherFact(
      SchemaVersions.ResearcherFact,
      r,
      windowId,
      window,
      name,
      Vector(name),
      externalIds,
      publications,
      d,
      average,
      7,
      11,
      componentId("c1"),
      d + 40,
      Some(communityId("k1")),
      Some(math.min(2L, d).toInt),
      Some(0.5),
      sorted,
      venues,
      works.take(publications.toInt),
      Vector.empty,
      Vector.empty,
      prov(r, SchemaVersions.ResearcherFact)
    )
    checked(
      ResearcherFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.RESEARCHER_PROFILE,
        r,
        windowId,
        fact,
        identity,
        prov(r, SchemaVersions.FactFile)
      )
    )

  def community(
      key: String,
      windowId: String = AllYears,
      window: TimeWindow = AllWindow
  ): CommunityFactRow =
    val id = communityId(key)
    val fact = CommunityFact(
      SchemaVersions.CommunityFact,
      id,
      windowId,
      window,
      12,
      Vector(MemberDegree(rid("Member A"), 9), MemberDegree(rid("Member B"), 4)),
      Vector(RefCount(Venue, 5), RefCount("dblp-venue:journals/other", 3)),
      Vector.empty,
      Vector(work(1)),
      6,
      prov(id, SchemaVersions.CommunityFact)
    )
    checked(
      CommunityFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.COLLABORATION_COMMUNITY,
        id,
        windowId,
        fact,
        Vector(VenueName(Venue, "Example Conference")),
        prov(id, SchemaVersions.FactFile)
      )
    )

  def paper(
      n: Int,
      title: String,
      authorNames: Vector[String] = Vector("Author One", "Author Two", "Author Three"),
      year: Int = 2023,
      venueName: Option[String] = Some("Example Conference"),
      windowId: String = AllYears,
      window: TimeWindow = AllWindow
  ): WorkFactRow =
    val id = work(n)
    val ids = authorNames.map(rid)
    val fact = WorkFact(
      SchemaVersions.WorkFact,
      id,
      windowId,
      window,
      title,
      year,
      Some(Venue),
      ids,
      ids.size,
      Vector.empty,
      prov(id, SchemaVersions.WorkFact)
    )
    checked(
      WorkFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.PAPER_ABSTRACT,
        id,
        windowId,
        fact,
        authorNames
          .zip(ids)
          .take(FactFileContract.MaxAuthorNames)
          .map((nm, i) => AuthorName(i, nm)),
        ids.size,
        venueName,
        prov(id, SchemaVersions.FactFile)
      )
    )

  def path(
      names: Vector[String] = Vector("Path Source", "Path Middle", "Path Target")
  ): PathFactRow =
    val id = s"sc:path-evidence:${sha(names.mkString("|"))}"
    val ids = names.map(rid)
    val hops = ids
      .sliding(2)
      .zipWithIndex
      .map { (pair, i) =>
        PathHop(
          pair(0),
          pair(1),
          s"sc:coauthor-edge:${sha(pair.mkString("|"))}",
          2L + i,
          2019 + i,
          2020 + i,
          Vector(work(10 + i))
        )
      }
      .toVector
    val fact = PathFact(
      SchemaVersions.PathFact,
      id,
      AllYears,
      AllWindow,
      ids.head,
      ids.last,
      PathStatus.CONNECTED,
      Some(ids.size - 1),
      ids,
      names,
      hops.map(_.jointPublicationCount).sum,
      Some(hops.map(_.firstCollaborationYear).min),
      Some(hops.map(_.lastCollaborationYear).max),
      hops.flatMap(_.representativeWorkIds).distinct,
      prov(id, SchemaVersions.PathFact)
    )
    checked(
      PathFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.COLLABORATION_PATH,
        id,
        AllYears,
        fact,
        hops,
        prov(id, SchemaVersions.FactFile)
      )
    )

  def unconnectedPath: PathFactRow =
    val id = s"sc:path-evidence:${sha("unconnected")}"
    val fact = PathFact(
      SchemaVersions.PathFact,
      id,
      AllYears,
      AllWindow,
      rid("Lonely One"),
      rid("Lonely Two"),
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH,
      None,
      Vector.empty,
      Vector.empty,
      0,
      None,
      None,
      Vector.empty,
      prov(id, SchemaVersions.PathFact)
    )
    checked(
      PathFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.COLLABORATION_PATH,
        id,
        AllYears,
        fact,
        Vector.empty,
        prov(id, SchemaVersions.FactFile)
      )
    )

  def institution(key: String, name: String): TopicInstitutionFactRow =
    val id = s"openalex:I$key"
    val inst = Institution(
      SchemaVersions.Institution,
      id,
      name,
      Some("https://ror.org/04c4dkn09"),
      Some("CN"),
      prov("A5012591589", SchemaVersions.Institution, SourceType.OPENALEX)
    )
    checked(
      TopicInstitutionFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
        id,
        AllYears,
        SummarySubject.INSTITUTION,
        Some(inst),
        None,
        prov("A5012591589", SchemaVersions.FactFile, SourceType.OPENALEX)
      )
    )

  def topic(key: String, name: String): TopicInstitutionFactRow =
    val id = s"openalex:T$key"
    val t = Topic(
      SchemaVersions.Topic,
      id,
      name,
      Some("openalex:T1"),
      prov(id, SchemaVersions.Topic, SourceType.OPENALEX)
    )
    checked(
      TopicInstitutionFactRow(
        SchemaVersions.FactFile,
        VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
        id,
        AllYears,
        SummarySubject.TOPIC,
        None,
        Some(t),
        prov(id, SchemaVersions.FactFile, SourceType.OPENALEX)
      )
    )

  /** The JSON line of any fact row (validated). */
  def lineOf(row: scholarchain.rag.semantic.FactRow): String =
    import scholarchain.rag.semantic.FactRow as F
    row match
      case F.Researcher(r)       => json(r)
      case F.Community(r)        => json(r)
      case F.Paper(r)            => json(r)
      case F.Path(r)             => json(r)
      case F.TopicInstitution(r) => json(r)

  /** The all-years fixture corpus, sorted by entity ID within each type. */
  lazy val corpus: Vector[scholarchain.rag.semantic.FactRow] =
    import scholarchain.rag.semantic.FactRow
    val researchers = Vector(
      researcher(
        "Josiah Carberry",
        id = Some("orcid:0000-0002-1825-0097"),
        externalIds = Vector(ExternalId("ORCID", "0000-0002-1825-0097"))
      ),
      researcher("Ada Lovelace", publications = 2),
      researcher(
        "Wei Zhang",
        identity =
          ResearcherIdentityFacts(MergeStatus.REJECTED_HOMONYM, MatchOutcome.UNRESOLVED, 2, 0.6)
      ),
      researcher(
        "Maria Garcia",
        identity = ResearcherIdentityFacts(MergeStatus.MERGED, MatchOutcome.UNRESOLVED, 2, 0.99)
      ),
      researcher("Grace Hopper", average = 61.0)
    ).sortBy(_.entityId).map(FactRow.Researcher(_))
    val communities =
      Vector(community("k1"), community("k2")).sortBy(_.entityId).map(FactRow.Community(_))
    val papers = Vector(
      paper(1, "Graph Methods for Coauthorship Networks"),
      paper(
        2,
        "Top 10 Algorithms in Data Mining",
        authorNames = Vector("Xindong Wu", "Vipin Kumar")
      ),
      paper(3, "A Survey of Embeddings", venueName = None)
    ).sortBy(_.entityId).map(FactRow.Paper(_))
    val paths = Vector(path(), unconnectedPath).sortBy(_.entityId).map(FactRow.Path(_))
    val summaries = Vector(
      institution("126520041", "University of Science and Technology of China"),
      topic("10001", "Graph neural networks")
    ).sortBy(_.entityId).map(FactRow.TopicInstitution(_))
    researchers ++ communities ++ papers ++ paths ++ summaries

  /** Writes `rows` as a fact-file set (files and a valid fact-files manifest) under `root`; returns
    * the manifest path.
    */
  def writeFactFiles(
      root: Path,
      rows: Vector[scholarchain.rag.semantic.FactRow],
      graphRunId: String = GraphRunId
  ): Path =
    val hex = graphRunId.stripPrefix("sc:run:")
    val dir = root.resolve(FactFilesLayout.runDir(graphRunId))
    Files.createDirectories(dir)
    val files = VectorDocumentType.values.toVector.map { t =>
      val text = rows.filter(_.documentType == t).map(r => lineOf(r) + "\n").mkString
      val bytes = text.getBytes(StandardCharsets.UTF_8)
      Files.write(dir.resolve(FactFilesLayout.fileName(t)), bytes)
      FactFileEntry(
        FactFilesLayout.filePath(graphRunId, t),
        t,
        rows.count(_.documentType == t).toLong,
        bytes.length.toLong,
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
      )
    }
    val tables = FactFileContract.RequiredFieldSources
      .map(s => s.tableName -> s.sourceSchemaVersion)
      .distinct
      .map { (t, v) =>
        val p = s"run=$hex/tables/type=$t"
        FactSourceTable(t, p, v, 1, Vector(LoadFile(s"$p/part-00000.parquet", sha(t), 100)))
      }
    val m = FactFilesManifest(
      SchemaVersions.FactFilesManifest,
      graphRunId,
      AllYears,
      files,
      tables,
      FactFileContract.RequiredFieldSources
    )
    val mp = dir.resolve(FactFilesLayout.ManifestFileName)
    Files.writeString(mp, json(m))
    mp

  def tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

  def deleteTree(d: Path): Unit =
    if Files.exists(d) then
      Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
