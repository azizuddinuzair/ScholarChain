package scholarchain.spark

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPOutputStream

import scholarchain.core.config.*
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

/** A hand-checkable input fixture: Hadoop and entity-resolution run directories with the same
  * layout, manifests, and record formats as the real runs (JSON Lines of validated core records;
  * decisions gzip-compressed), plus decoy J06 and J08 outputs that are malformed JSON, so any read
  * of them fails the run.
  *
  * Graph (DBLP person names; "Dan Dee" and "Dan Dee 0001" merge into one researcher "D"):
  * {{{
  * W01 2001  Ann One, Ann Two, Ann Three                 (triangle A)
  * W02 2009  Ann One, Ann Two, Ann Three, Bo Bridge      (the 4-author paper; window boundary)
  * W03 2010  Cy One [ORCID], Cy Two, Cy Three            (triangle C; window boundary)
  * W04 2012  Bo Bridge, Cy One, Cy Two                   (Bo Bridge joins the two dense groups)
  * W05 2005  Di One, Dan Dee
  * W06 2015  Di One, Dan Dee 0001                        (repeated pair across years, after merge)
  * W07 2015  Di One, Dan Dee, Dan Dee 0001               (self-pair after merge; duplicate pair)
  * W08 2003  Sol Solo                                    (single-author only)
  * W09 ----  Ann Three, Cy Three                         (yearless: in no window)
  * W10 2011  Uma Un, Uma Un 0002                         (UNRESOLVED: not merged)
  * W11 2016  Xi Xu, Xi Xu 0001, Xi Xu 0002               (ACCEPTED chain + CONFLICT: not merged)
  * W12 2017  Oz Ode, Oz Ode 0001                         (ACCEPTED chain of 4 > cap 3: not merged)
  * W13 2017  Oz Ode 0002, Oz Ode 0003
  * W14 2018  Lu Lam, Lu Lam 0001                         (LLM-adjudicated ACCEPTED: UNRESOLVED)
  * }}}
  * Ann One links (ACCEPTED) to an ORCID profile, which gives her researcher ID and institution. Cy
  * Two links (ACCEPTED) to an OpenAlex work mention with author ID A123. The OpenAlex work W100
  * links (ACCEPTED work decision) to W01 and brings topic T1.
  */
object GraphFixture:
  val Snapshot = "2026-11-01"
  val OrcidSnapshot = "2026-10-13"
  val OpenAlexSnapshot = "api-2026-11-13"
  val IdentityVersion = "sc-id-v1"
  val ErPolicy = "er-v1"
  val AnnOrcid = "0000-0002-1825-0097"
  val CyOneOrcid = "0000-0001-5109-3700"
  val CyTwoOpenAlex = "A123"
  val InstitutionId = "ror:01abcde"
  val TopicId = "openalex:T1"

  val AllYears = NamedWindow("all-years", TimeWindow(1000, 9999))
  val W2000 = NamedWindow("w2000", TimeWindow(2000, 2009))
  val W2010 = NamedWindow("w2010", TimeWindow(2010, 2019))

  /** A fixture DBLP work. `orcids` maps an author position to the ORCID on that DBLP mention. */
  final case class FWork(
      n: Int,
      year: Option[Int],
      authors: Vector[String],
      orcids: Map[Int, String] = Map.empty
  ):
    val key: String = f"conf/fx/W$n%02d"
    val workId: String = s"dblp:$key"
    def mention(pos: Int): String = MentionId.of(SourceType.DBLP, key, pos)

  val works: Vector[FWork] = Vector(
    FWork(1, Some(2001), Vector("Ann One", "Ann Two", "Ann Three")),
    FWork(2, Some(2009), Vector("Ann One", "Ann Two", "Ann Three", "Bo Bridge")),
    FWork(3, Some(2010), Vector("Cy One", "Cy Two", "Cy Three"), Map(0 -> CyOneOrcid)),
    FWork(4, Some(2012), Vector("Bo Bridge", "Cy One", "Cy Two")),
    FWork(5, Some(2005), Vector("Di One", "Dan Dee")),
    FWork(6, Some(2015), Vector("Di One", "Dan Dee 0001")),
    FWork(7, Some(2015), Vector("Di One", "Dan Dee", "Dan Dee 0001")),
    FWork(8, Some(2003), Vector("Sol Solo")),
    FWork(9, None, Vector("Ann Three", "Cy Three")),
    FWork(10, Some(2011), Vector("Uma Un", "Uma Un 0002")),
    FWork(11, Some(2016), Vector("Xi Xu", "Xi Xu 0001", "Xi Xu 0002")),
    FWork(12, Some(2017), Vector("Oz Ode", "Oz Ode 0001")),
    FWork(13, Some(2017), Vector("Oz Ode 0002", "Oz Ode 0003")),
    FWork(14, Some(2018), Vector("Lu Lam", "Lu Lam 0001"))
  )
  def w(n: Int): FWork = works.find(_.n == n).get
  def workId(n: Int): String = w(n).workId

  /** Researcher ID of an unmerged DBLP name without external IDs. */
  def scId(name: String): String =
    ResearcherId
      .scholarChainIdentity(IdentityVersion, CanonicalResearcherId.AnchorPrefix + name)
      .toOption
      .get

  /** Expected researcher ID per DBLP name ("Dan Dee 0001" maps to the merged researcher). */
  val researcherIdOf: Map[String, String] =
    works.flatMap(_.authors).distinct.map(n => n -> scId(n)).toMap ++ Map(
      "Ann One" -> s"orcid:$AnnOrcid",
      "Cy One" -> s"orcid:$CyOneOrcid",
      "Cy Two" -> s"openalex:$CyTwoOpenAlex",
      "Dan Dee 0001" -> scId("Dan Dee")
    )

  /** Short labels for the canonical researchers (D = the merged Dan Dee researcher). */
  val label: Map[String, String] = Map(
    "Ann One" -> "A1",
    "Ann Two" -> "A2",
    "Ann Three" -> "A3",
    "Bo Bridge" -> "B",
    "Cy One" -> "C1",
    "Cy Two" -> "C2",
    "Cy Three" -> "C3",
    "Di One" -> "D1",
    "Dan Dee" -> "D",
    "Sol Solo" -> "S",
    "Uma Un" -> "U",
    "Uma Un 0002" -> "U2",
    "Xi Xu" -> "X",
    "Xi Xu 0001" -> "X1",
    "Xi Xu 0002" -> "X2",
    "Oz Ode" -> "O",
    "Oz Ode 0001" -> "O1",
    "Oz Ode 0002" -> "O2",
    "Oz Ode 0003" -> "O3",
    "Lu Lam" -> "L",
    "Lu Lam 0001" -> "L1"
  )
  val labelOfId: Map[String, String] = label.map((name, l) => researcherIdOf(name) -> l)
  val idOfLabel: Map[String, String] = labelOfId.map(_.swap)

  private def canonicalPair(x: String, y: String): ResearcherPair =
    if x < y then ResearcherPair(x, y) else ResearcherPair(y, x)

  /** Explicit benchmark pair C3 / A2: three hops apart (C3 - C2 - B - A2 by smallest-ID parents).
    */
  lazy val explicitPathPair: ResearcherPair = canonicalPair(idOfLabel("C3"), idOfLabel("A2"))

  /** Explicit benchmark pair S / D: in different components (not connected). */
  lazy val explicitDisconnectedPair: ResearcherPair = canonicalPair(idOfLabel("S"), idOfLabel("D"))

  def settings(sparkCfg: SparkConfig): GraphSettings =
    GraphSettings("config-v4", IdentityVersion, ErPolicy, sparkCfg)

  def sparkConfig(root: Path, checkpointDir: String): SparkConfig = SparkConfig(
    graphPolicyVersion = "graph-v1",
    inputs = SparkInputsConfig(root.resolve("er").toString, root.resolve("hadoop").toString),
    outputRoot = root.resolve("graph").toString,
    checkpointDir = checkpointDir,
    partitions = 2,
    checkpointInterval = 2,
    windows = Vector(AllYears, W2000, W2010),
    allYearsWindowId = AllYears.windowId,
    maxMergeClusterSize = 3,
    representativeWorkCap = 2,
    maxTeamWorkCap = 2,
    temporalDeltaTopK = 5,
    iterations = SparkIterationsConfig(connectedComponents = 20, labelPropagation = 20, kCore = 20),
    paths = SparkPathsConfig(maxDepth = 4, maxSources = 10),
    benchmark = BenchmarkPairsConfig(
      topK = 3,
      randomPairs = 2,
      seed = 7L,
      explicitPairs = Vector(explicitPathPair, explicitDisconnectedPair)
    ),
    distance = DistanceEstimateConfig(sampleSize = 3, seed = 7L, depthCap = 6)
  )

  // ---- Record builders -----------------------------------------------------------------------

  private def enc[T](value: T)(using c: WireContract[T]): String =
    Wire
      .encode(value)
      .fold(e => throw new IllegalStateException(s"fixture record invalid: $e"), identity)

  private val hadoopInputs = RunInputs(
    schemaVersion = SchemaVersions.RunManifest,
    pipeline = "scholarchain-hadoop-phase4",
    codeVersion = "fixture",
    configHash = TextHash.of("fixture-hadoop-config"),
    inputSnapshots = Map("dblp:fixture/dblp.xml" -> Snapshot),
    policyVersions = Map("entityResolution" -> ErPolicy),
    parameters = Map.empty
  )
  val hadoopManifest: RunManifest = RunManifest.create(hadoopInputs, 1).toOption.get
  val hadoopRunId: String = hadoopManifest.runId

  def erManifest(matchDecisionSchema: String, erPolicy: String): RunManifest =
    RunManifest
      .create(
        RunInputs(
          schemaVersion = SchemaVersions.RunManifest,
          pipeline = "scholarchain-er-decisions",
          codeVersion = "fixture",
          configHash = TextHash.of("fixture-er-config"),
          inputSnapshots = Map(GraphInputs.PipelineRunKey -> hadoopRunId),
          policyVersions =
            Map("entityResolution" -> erPolicy, "matchDecision" -> matchDecisionSchema),
          parameters = Map.empty
        ),
        1
      )
      .toOption
      .get
  val erRunId: String = erManifest(SchemaVersions.MatchDecision, ErPolicy).runId

  private def prov(
      dataset: SourceType,
      id: String,
      snapshot: String,
      version: String,
      runId: String
  ) =
    Provenance(Vector(SourceRef(dataset, id, snapshot)), runId, Some(ErPolicy), None, None, version)

  private def mentionOrcid(fw: FWork, pos: Int): Option[String] = fw.orcids.get(pos)

  def workRecord(fw: FWork): WorkRecord = WorkRecord(
    schemaVersion = SchemaVersions.Work,
    workId = fw.workId,
    source = SourceType.DBLP,
    sourceRecordId = fw.key,
    title = s"Fixture work ${fw.n}",
    normalizedTitle = s"fixture work ${fw.n}",
    year = fw.year,
    venueId = Some("dblp-venue:conf/fx"),
    doi = None,
    arxivId = None,
    publicationType = Some("inproceedings"),
    authors = fw.authors.zipWithIndex.map((name, pos) =>
      AuthorMention(fw.mention(pos), pos, name, name.toLowerCase, mentionOrcid(fw, pos), None, None)
    ),
    topicIds = Vector.empty,
    abstractTextRef = None,
    provenance = prov(SourceType.DBLP, fw.key, Snapshot, SchemaVersions.Work, hadoopRunId)
  )

  /** A second DBLP record with W08's work ID (like two book editions sharing a DOI), without
    * authors, whose DBLP key sorts before W08's. The Work node must keep W08's own record (the one
    * its team was built from), not the smallest key.
    */
  val duplicateWork: WorkRecord = workRecord(w(8)).copy(
    sourceRecordId = "conf/fx/A08",
    title = "Fixture work 8, second edition",
    normalizedTitle = "fixture work 8 second edition",
    year = Some(2019),
    authors = Vector.empty,
    provenance = prov(SourceType.DBLP, "conf/fx/A08", Snapshot, SchemaVersions.Work, hadoopRunId)
  )

  def authorPapers(fw: FWork): Vector[AuthorPaperRecord] =
    fw.authors.zipWithIndex.map((name, pos) =>
      AuthorPaperRecord(
        schemaVersion = SchemaVersions.AuthorPaper,
        mentionId = fw.mention(pos),
        workId = fw.workId,
        authorPosition = pos,
        rawName = name,
        normalizedName = name.toLowerCase,
        year = fw.year,
        teamSize = fw.authors.size,
        orcid = mentionOrcid(fw, pos),
        sourceAuthorId = None,
        affiliationRaw = None,
        provenance =
          prov(SourceType.DBLP, fw.key, Snapshot, SchemaVersions.AuthorPaper, hadoopRunId)
      )
    )

  def team(fw: FWork): MentionTeam = MentionTeam(
    schemaVersion = SchemaVersions.MentionTeam,
    workId = fw.workId,
    year = fw.year,
    mentionIds = fw.authors.indices.map(fw.mention).toVector,
    teamSize = fw.authors.size,
    provenance = prov(SourceType.DBLP, fw.key, Snapshot, SchemaVersions.MentionTeam, hadoopRunId)
  )

  val venue: Venue = Venue(
    SchemaVersions.Venue,
    "dblp-venue:conf/fx",
    "FX",
    "fx",
    Some("conference"),
    Vector.empty,
    prov(SourceType.DBLP, "conf/fx/000001", Snapshot, SchemaVersions.Venue, hadoopRunId)
  )

  val openAlexMention: String = MentionId.of(SourceType.OPENALEX, "W100", 0)
  val sourceWork: WorkRecord = WorkRecord(
    schemaVersion = SchemaVersions.Work,
    workId = "openalex:W100",
    source = SourceType.OPENALEX,
    sourceRecordId = "W100",
    title = "Fixture work 1",
    normalizedTitle = "fixture work 1",
    year = Some(2001),
    venueId = None,
    doi = None,
    arxivId = None,
    publicationType = Some("article"),
    authors = Vector(
      AuthorMention(openAlexMention, 0, "Cy Two", "cy two", None, Some(CyTwoOpenAlex), None)
    ),
    topicIds = Vector(TopicId),
    abstractTextRef = None,
    provenance =
      prov(SourceType.OPENALEX, "W100", OpenAlexSnapshot, SchemaVersions.Work, hadoopRunId)
  )

  val profileId: String = SourceAuthorProfileId.of(SourceType.ORCID, AnnOrcid).toOption.get
  val profile: SourceAuthorProfile = SourceAuthorProfile(
    schemaVersion = SchemaVersions.SourceAuthorProfile,
    profileId = profileId,
    sourceType = SourceType.ORCID,
    sourceAuthorId = AnnOrcid,
    displayName = Some("Ann One"),
    givenNames = Some("Ann"),
    familyName = Some("One"),
    nameVariants = Vector.empty,
    orcid = Some(AnnOrcid),
    openAlexAuthorId = None,
    affiliations = Vector(
      ProfileAffiliation(
        AffiliationKind.EMPLOYMENT,
        "Fixture University",
        Some(InstitutionId),
        None,
        None,
        None,
        None
      )
    ),
    externalIds = Vector.empty,
    provenance = prov(
      SourceType.ORCID,
      AnnOrcid,
      OrcidSnapshot,
      SchemaVersions.SourceAuthorProfile,
      hadoopRunId
    )
  )

  /** Another ORCID source-author profile without affiliations (for the merge-guard fixture). */
  def orcidProfile(orcid: String, givenName: String, family: String): SourceAuthorProfile =
    profile.copy(
      profileId = SourceAuthorProfileId.of(SourceType.ORCID, orcid).toOption.get,
      sourceAuthorId = orcid,
      displayName = Some(s"$givenName $family"),
      givenNames = Some(givenName),
      familyName = Some(family),
      orcid = Some(orcid),
      affiliations = Vector.empty,
      provenance = prov(
        SourceType.ORCID,
        orcid,
        OrcidSnapshot,
        SchemaVersions.SourceAuthorProfile,
        hadoopRunId
      )
    )

  val topic: Topic = Topic(
    SchemaVersions.Topic,
    TopicId,
    "Fixture topic",
    None,
    prov(SourceType.OPENALEX, "W100", OpenAlexSnapshot, SchemaVersions.Topic, hadoopRunId)
  )
  val institution: Institution = Institution(
    SchemaVersions.Institution,
    InstitutionId,
    "Fixture University",
    Some("https://ror.org/01abcde"),
    Some("NL"),
    prov(SourceType.ORCID, AnnOrcid, OrcidSnapshot, SchemaVersions.Institution, hadoopRunId)
  )
  // A second institution no researcher links to: it must not become a node.
  val unlinkedInstitution: Institution =
    institution.copy(institutionId = "ror:09zzzzz", name = "Other")

  /** One fixture researcher decision. Mention references are (work number, position). */
  final case class FDecision(
      a: (SourceType, String, String),
      b: (SourceType, String, String),
      bKind: MatchRefKind,
      outcome: MatchOutcome,
      path: MatchPath,
      confidence: Double
  )

  /** The decision reference of the DBLP mention at `pos` of `fw`. */
  def mentionRef(fw: FWork, pos: Int): (SourceType, String, String) =
    (SourceType.DBLP, fw.key, fw.mention(pos))

  private def dblpRef(n: Int, pos: Int): (SourceType, String, String) = mentionRef(w(n), pos)

  val researcherDecisions: Vector[FDecision] = Vector(
    FDecision(
      dblpRef(5, 1),
      dblpRef(6, 1),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.95
    ),
    FDecision(
      dblpRef(7, 1),
      dblpRef(7, 2),
      MatchRefKind.MENTION,
      MatchOutcome.REJECTED,
      MatchPath.PROBABILISTIC,
      0.2
    ),
    FDecision(
      dblpRef(10, 0),
      dblpRef(10, 1),
      MatchRefKind.MENTION,
      MatchOutcome.UNRESOLVED,
      MatchPath.PROBABILISTIC,
      0.7
    ),
    FDecision(
      dblpRef(11, 0),
      dblpRef(11, 1),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.96
    ),
    FDecision(
      dblpRef(11, 1),
      dblpRef(11, 2),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.97
    ),
    FDecision(
      dblpRef(11, 0),
      dblpRef(11, 2),
      MatchRefKind.MENTION,
      MatchOutcome.CONFLICT,
      MatchPath.EXACT_ID,
      1.0
    ),
    FDecision(
      dblpRef(12, 0),
      dblpRef(12, 1),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.95
    ),
    FDecision(
      dblpRef(12, 1),
      dblpRef(13, 0),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.95
    ),
    FDecision(
      dblpRef(13, 0),
      dblpRef(13, 1),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.95
    ),
    FDecision(
      dblpRef(14, 0),
      dblpRef(14, 1),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.LLM_ADJUDICATED,
      0.9
    ),
    FDecision(
      dblpRef(1, 0),
      (SourceType.ORCID, AnnOrcid, profileId),
      MatchRefKind.SOURCE_AUTHOR_PROFILE,
      MatchOutcome.ACCEPTED,
      MatchPath.EXACT_ID,
      1.0
    ),
    FDecision(
      dblpRef(3, 1),
      (SourceType.OPENALEX, "W100", openAlexMention),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.EXACT_ID,
      1.0
    ),
    FDecision(
      dblpRef(1, 1),
      dblpRef(2, 1),
      MatchRefKind.MENTION,
      MatchOutcome.ACCEPTED,
      MatchPath.PROBABILISTIC,
      0.99
    )
  )

  def decisionRecord(d: FDecision): MatchDecision =
    val (aSrc, aRec, aId) = d.a
    val (bSrc, bRec, bId) = d.b
    val snapshotOf = Map(
      SourceType.DBLP -> Snapshot,
      SourceType.ORCID -> OrcidSnapshot,
      SourceType.OPENALEX -> OpenAlexSnapshot
    )
    // Mention-to-mention decisions are stored in canonical order (sourceId < targetId).
    val ((sId, sKind), (tId, tKind)) =
      if d.bKind == MatchRefKind.MENTION && bId < aId then
        ((bId, MatchRefKind.MENTION), (aId, MatchRefKind.MENTION))
      else ((aId, MatchRefKind.MENTION), (bId, d.bKind))
    val llm = d.path == MatchPath.LLM_ADJUDICATED
    MatchDecision(
      schemaVersion = SchemaVersions.MatchDecision,
      entityKind = MatchEntityKind.RESEARCHER,
      sourceKind = sKind,
      sourceId = sId,
      targetKind = tKind,
      targetId = tId,
      featureSetVersion = "mf-v2",
      features = Map("name_jaro_winkler" -> 1.0),
      rulesFired = Vector("SCORING_RULES:er-rules-2"),
      matchPath = d.path,
      decision = d.outcome,
      confidence = d.confidence,
      reasonCodes = Vector("FIXTURE"),
      decidedAt = "2026-11-16T00:00:00Z",
      provenance = Provenance(
        SourceRef.canonical(
          Vector(SourceRef(aSrc, aRec, snapshotOf(aSrc)), SourceRef(bSrc, bRec, snapshotOf(bSrc)))
        ),
        erRunId,
        Some(ErPolicy),
        Option.when(llm)("fixture-model"),
        Option.when(llm)("adjudicate-v1"),
        SchemaVersions.MatchDecision
      )
    )

  val workDecision: MatchDecision = MatchDecision(
    schemaVersion = SchemaVersions.MatchDecision,
    entityKind = MatchEntityKind.WORK,
    sourceKind = MatchRefKind.SOURCE_RECORD,
    sourceId = "OPENALEX:W100",
    targetKind = MatchRefKind.WORK,
    targetId = workId(1),
    featureSetVersion = "mf-v2",
    features = Map("title_exact" -> 1.0),
    rulesFired = Vector("SCORING_RULES:er-rules-2"),
    matchPath = MatchPath.PROBABILISTIC,
    decision = MatchOutcome.ACCEPTED,
    confidence = 0.98,
    reasonCodes = Vector("FIXTURE"),
    decidedAt = "2026-11-16T00:00:00Z",
    provenance = Provenance(
      SourceRef.canonical(
        Vector(
          SourceRef(SourceType.OPENALEX, "W100", OpenAlexSnapshot),
          SourceRef(SourceType.DBLP, w(1).key, Snapshot)
        )
      ),
      erRunId,
      Some(ErPolicy),
      None,
      None,
      SchemaVersions.MatchDecision
    )
  )

  // ---- Writing the fixture ---------------------------------------------------------------------

  private def writeText(p: Path, text: String): Unit =
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))

  private def writeGzip(p: Path, text: String): Unit =
    Files.createDirectories(p.getParent)
    val bytes = new ByteArrayOutputStream()
    val gz = new GZIPOutputStream(bytes)
    gz.write(text.getBytes(StandardCharsets.UTF_8))
    gz.close()
    Files.write(p, bytes.toByteArray)

  private def lines(xs: Seq[String]): String = xs.map(_ + "\n").mkString

  /** Writes the fixture under `root` (`root/hadoop`, `root/er`) and returns `root`.
    *
    * @param matchDecisionSchema
    *   schema version written into the ER run manifest (tests of the input guard change it).
    * @param extraWorks
    *   DBLP works added to [[works]] (the merge-guard fixture; the shared fixture adds none).
    * @param extraDecisions
    *   researcher decisions added to [[researcherDecisions]].
    * @param extraProfiles
    *   source-author profiles added to [[profile]].
    */
  def write(
      root: Path,
      matchDecisionSchema: String = SchemaVersions.MatchDecision,
      erPolicy: String = ErPolicy,
      extraWorks: Vector[FWork] = Vector.empty,
      extraDecisions: Vector[FDecision] = Vector.empty,
      extraProfiles: Vector[SourceAuthorProfile] = Vector.empty
  ): Path =
    val runDir =
      root.resolve(s"hadoop/snapshot=dblp-$Snapshot/run=${hadoopRunId.stripPrefix("sc:run:")}")
    val allWorks = works ++ extraWorks
    val tables: Vector[(String, Vector[String])] = Vector(
      GraphInputs.HadoopOutputs.Works -> (allWorks.map(fw => enc(workRecord(fw))) :+ enc(
        duplicateWork
      )),
      GraphInputs.HadoopOutputs.SourceWorks -> Vector(enc(sourceWork)),
      GraphInputs.HadoopOutputs.AuthorPapers -> allWorks.flatMap(authorPapers).map(enc(_)),
      GraphInputs.HadoopOutputs.Teams -> allWorks.map(fw => enc(team(fw))),
      GraphInputs.HadoopOutputs.Venues -> Vector(enc(venue)),
      GraphInputs.HadoopOutputs.Profiles -> (profile +: extraProfiles).map(enc(_)),
      GraphInputs.HadoopOutputs.Topics -> Vector(enc(topic)),
      GraphInputs.HadoopOutputs.Institutions -> Vector(enc(institution), enc(unlinkedInstitution))
    )
    tables.foreach { (rel, rows) =>
      // Two part files per output, as a multi-reducer Hadoop job writes them.
      val (first, second) = rows.splitAt(rows.size / 2)
      writeText(runDir.resolve(s"$rel/part-r-00000"), lines(first))
      writeText(runDir.resolve(s"$rel/part-r-00001"), lines(second))
      writeText(runDir.resolve(s"$rel/_SUCCESS"), "")
    }
    // Decoys: the ER match candidates (J06) and the Hadoop mention pairs (J08) must never be read.
    writeText(
      runDir.resolve("J06-candidates/candidates/match-candidate-v4/part-r-00000"),
      "{not json\n"
    )
    writeText(
      runDir.resolve("J08-pairs/pairs/mention-pair-candidate-v1/part-r-00000"),
      "{not json\n"
    )
    writeText(runDir.resolve("run-manifest.json"), enc(hadoopManifest))
    val outputs = tables
      .map((rel, rows) =>
        ujson.Obj(
          "output" -> rel,
          "partitions" -> 2,
          "records" -> rows.size,
          "sha256" -> ("0" * 64)
        )
      )
    writeText(
      runDir.resolve("run-outputs.json"),
      ujson.write(
        ujson.Obj(
          "format" -> "run-outputs-v1",
          "runId" -> hadoopRunId,
          "jobs" -> ujson.Arr(ujson.Obj("stage" -> "all", "outputs" -> ujson.Arr(outputs*)))
        )
      )
    )

    val er = root.resolve("er")
    writeText(er.resolve("run-manifest.json"), enc(erManifest(matchDecisionSchema, erPolicy)))
    val byOutcome = (researcherDecisions ++ extraDecisions).map(decisionRecord).groupBy(_.decision)
    MatchOutcome.values.foreach { o =>
      val rows = byOutcome.getOrElse(o, Vector.empty).map(enc(_))
      writeGzip(
        er.resolve(s"${GraphInputs.ErOutputs.Researcher}/${o.toString.toLowerCase}.jsonl.gz"),
        lines(rows)
      )
      val workRows = if o == MatchOutcome.ACCEPTED then Vector(enc(workDecision)) else Vector.empty
      writeGzip(
        er.resolve(s"${GraphInputs.ErOutputs.Work}/${o.toString.toLowerCase}.jsonl.gz"),
        lines(workRows)
      )
    }
    root
