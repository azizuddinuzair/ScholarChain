package scholarchain.spark

import java.nio.file.Files

import org.apache.spark.sql.Row
import org.apache.spark.sql.types.{IntegerType, LongType, StructField, StructType}

import scholarchain.core.model.*

import GraphFixture.*

/** Merge guards of Phase 6 repair 01 on a small known graph: the shared [[GraphFixture]] plus the
  * single-author works and decisions below, run through job 1 only (fresh output root).
  *
  * {{{
  * W21 Hal Hom 0006 -A- W22 Hal Hom -A- W23 Hal Hom 0017   different numbers: REJECTED_HOMONYM (H1)
  * W24 Sam Su 0001 -A- W25 Sam-Su 0001 -A- W26 Sam Su      one number, two spellings: MERGED
  * W27 Ida Id [ORCID OA] -A- W28 I. Id (-A- profile OB)    two ORCIDs: REJECTED_ID_CONFLICT (H2)
  * W29 Ivy Iv 0001 [OC] -A- W30 Ivy Iv 0002 [OD]           H2 and H1: REJECTED_ID_CONFLICT (order)
  * W31 Ola Ol [OE] -A- W32 O. Ol [OE]                      one ORCID twice: MERGED
  * W33 Cal Co -CONFLICT- W34 Cal Coe                       CONFLICT only: both UNMERGED (m2)
  * W35 Rex Re -REJECTED- W36 Rex Ree                       REJECTED only: both UNMERGED (m2)
  * }}}
  * The shared fixture already covers CONFLICT before HOMONYM (Xi Xu 0001 / 0002 with a CONFLICT)
  * and OVERSIZE before HOMONYM (the Oz Ode chain of four names).
  */
object MergeGuardFixture:
  val OA = "0000-0002-1111-1115"
  val OB = "0000-0003-2222-2221"
  val OC = "0000-0004-3333-3338"
  val OD = "0000-0005-4444-4444"
  val OE = "0000-0006-5555-5550"

  private def single(n: Int, name: String, orcid: Option[String] = None): FWork =
    FWork(n, Some(2012), Vector(name), orcid.map(0 -> _).toMap)

  val works: Vector[FWork] = Vector(
    single(21, "Hal Hom 0006"),
    single(22, "Hal Hom"),
    single(23, "Hal Hom 0017"),
    single(24, "Sam Su 0001"),
    single(25, "Sam-Su 0001"),
    single(26, "Sam Su"),
    single(27, "Ida Id", Some(OA)),
    single(28, "I. Id"),
    single(29, "Ivy Iv 0001", Some(OC)),
    single(30, "Ivy Iv 0002", Some(OD)),
    single(31, "Ola Ol", Some(OE)),
    single(32, "O. Ol", Some(OE)),
    single(33, "Cal Co"),
    single(34, "Cal Coe"),
    single(35, "Rex Re"),
    single(36, "Rex Ree")
  )
  private def g(n: Int): FWork = works.find(_.n == n).get

  val profileB: SourceAuthorProfile = orcidProfile(OB, "I.", "Id")

  private def mm(a: Int, b: Int, o: MatchOutcome, conf: Double): FDecision =
    FDecision(
      mentionRef(g(a), 0),
      mentionRef(g(b), 0),
      MatchRefKind.MENTION,
      o,
      MatchPath.PROBABILISTIC,
      conf
    )

  val decisions: Vector[FDecision] = Vector(
    mm(21, 22, MatchOutcome.ACCEPTED, 0.95),
    mm(22, 23, MatchOutcome.ACCEPTED, 0.95),
    mm(24, 25, MatchOutcome.ACCEPTED, 0.9),
    mm(25, 26, MatchOutcome.ACCEPTED, 0.92),
    mm(27, 28, MatchOutcome.ACCEPTED, 0.93),
    FDecision(
      mentionRef(g(28), 0),
      (SourceType.ORCID, OB, profileB.profileId),
      MatchRefKind.SOURCE_AUTHOR_PROFILE,
      MatchOutcome.ACCEPTED,
      MatchPath.EXACT_ID,
      1.0
    ),
    mm(29, 30, MatchOutcome.ACCEPTED, 0.94),
    mm(31, 32, MatchOutcome.ACCEPTED, 0.91),
    mm(33, 34, MatchOutcome.CONFLICT, 1.0),
    mm(35, 36, MatchOutcome.REJECTED, 0.1)
  )

  lazy val result: PipelineResult =
    val root = GraphFixture.write(
      Files.createTempDirectory("scholarchain-graph-merge-guards"),
      extraWorks = works,
      extraDecisions = decisions,
      extraProfiles = Vector(profileB)
    )
    val s =
      GraphFixture.settings(
        GraphFixture.sparkConfig(root, SparkTestSession.checkpointRoot.toString)
      )
    val spark = SparkTestSession.spark
    val in = GraphInputs.load(spark, s.spark.inputs.erRunDir, s.spark.inputs.hadoopOutputRoot, s)
    GraphPipeline.run(spark, in, s, s.spark.outputRoot, Vector(Stage.Identity), "merge-guards")

  /** Researchers by each of their DBLP person names. */
  lazy val byName: Map[String, CanonicalResearcher] =
    SparkTestSession.spark.read
      .parquet(s"${result.runDir}/nodes/type=researcher")
      .collect()
      .toVector
      .map(RecordRows.researcher)
      .flatMap(r => r.dblpPersonNames.map(_ -> r))
      .toMap

  lazy val resolutionByName: Map[String, MentionResolution] =
    SparkTestSession.spark.read
      .parquet(s"${result.runDir}/edges/type=resolves-to")
      .collect()
      .toVector
      .map(RecordRows.mentionResolution)
      .map(m => m.dblpPersonName -> m)
      .toMap

  def counter(name: String): Long = result.ledger.counter(name)

class MergeGuardSuite extends SparkSuite:
  import MergeGuardFixture.*

  private def separate(names: Seq[String], status: MergeStatus, size: Int): Unit =
    names.foreach { n =>
      val r = byName(n)
      assertEquals(r.dblpPersonNames, Vector(n), n)
      assertEquals(r.mergeStatus, status, n)
      assertEquals(r.mergeClusterSize, size, n)
      assertEqualsDouble(r.identityConfidence, 1.0, 0.0)
      val m = resolutionByName(n)
      assertEquals(m.mergeStatus, status, n)
      assertEquals(m.resolutionPath, ResolutionPath.DBLP_PERSON_NAME, n)
      assertEquals(m.researcherId, r.researcherId, n)
    }
    assertEquals(names.map(byName(_).researcherId).distinct.size, names.size)

  test("H1: a cluster with two different homonym numbers is REJECTED_HOMONYM, names stay apart") {
    val names = Seq("Hal Hom", "Hal Hom 0006", "Hal Hom 0017")
    separate(names, MergeStatus.REJECTED_HOMONYM, 3)
    names.foreach(n => assertEquals(byName(n).researcherId, scId(n), n))
    assertEquals(counter("mergeClusters.REJECTED_HOMONYM"), 1L)
    assertEquals(counter("namesByMergeStatus.REJECTED_HOMONYM"), 3L)
    assertEquals(counter("mentionsByMergeStatus.REJECTED_HOMONYM"), 3L)
    assertEquals(
      result.ledger.notes.toMap.get("rejectedHomonymClusterExample1"),
      Some("Hal Hom | Hal Hom 0006 | Hal Hom 0017")
    )
  }

  test("H1: names sharing one homonym number in two spellings, plus the bare name, still merge") {
    val r = byName("Sam Su")
    assertEquals(r.mergeStatus, MergeStatus.MERGED)
    assertEquals(r.dblpPersonNames, Vector("Sam Su", "Sam Su 0001", "Sam-Su 0001"))
    assertEquals(r.mergeClusterSize, 3)
    assertEquals(r.researcherId, scId("Sam Su"))
    assertEqualsDouble(r.identityConfidence, 0.9, 1e-12)
    assertEquals(byName("Sam-Su 0001").researcherId, r.researcherId)
    assertEquals(
      resolutionByName("Sam-Su 0001").resolutionPath,
      ResolutionPath.ACCEPTED_LINK_MERGE
    )
    assertEquals(counter("mergedClustersWithHomonymSameNumber"), 1L)
    assertEquals(counter("mergedClustersWithHomonymDifferentNumbers"), 0L)
    assert(result.ledger.invariantResult("mergedClustersHaveOneHomonymNumber").passed)
  }

  test("H2: two different validated ORCIDs (mention and linked profile) block the merge") {
    separate(Seq("Ida Id", "I. Id"), MergeStatus.REJECTED_ID_CONFLICT, 2)
    assertEquals(byName("Ida Id").researcherId, s"orcid:$OA")
    assertEquals(byName("I. Id").researcherId, s"orcid:$OB")
    assertEquals(byName("I. Id").orcid, Some(OB))
    assertEquals(
      result.ledger.notes.toMap.get("rejectedIdConflictClusterExample1"),
      Some(s"I. Id | Ida Id [ORCIDs $OA, $OB]")
    )
  }

  test("guard order: a cluster with two ORCIDs and two homonym numbers is REJECTED_ID_CONFLICT") {
    separate(Seq("Ivy Iv 0001", "Ivy Iv 0002"), MergeStatus.REJECTED_ID_CONFLICT, 2)
    assertEquals(counter("mergeClusters.REJECTED_ID_CONFLICT"), 2L)
    assertEquals(counter("namesByMergeStatus.REJECTED_ID_CONFLICT"), 4L)
    // Clusters meeting each condition, whatever guard decided them: Ida and Ivy have two ORCIDs;
    // Xi Xu (CONFLICT), Oz Ode (OVERSIZE), Hal Hom, and Ivy Iv have two homonym numbers.
    assertEquals(counter("mergeClustersWithTwoOrcids"), 2L)
    assertEquals(counter("mergeClustersWithTwoHomonymNumbers"), 4L)
    assertEquals(byName("Xi Xu 0001").mergeStatus, MergeStatus.REJECTED_CONFLICT)
    assertEquals(byName("Oz Ode 0001").mergeStatus, MergeStatus.REJECTED_OVERSIZE)
  }

  test("H2: one ORCID carried by both names is not a conflict, and the cluster merges") {
    val r = byName("Ola Ol")
    assertEquals(r.mergeStatus, MergeStatus.MERGED)
    assertEquals(r.dblpPersonNames, Vector("O. Ol", "Ola Ol"))
    assertEquals(r.researcherId, s"orcid:$OE")
    assertEquals(r.orcid, Some(OE))
    assert(result.ledger.invariantResult("mergedResearchersHaveAtMostOneOrcid").passed)
  }

  test("m2: a CONFLICT-only pair and a REJECTED-only pair between separate names never merge") {
    separate(Seq("Cal Co", "Cal Coe"), MergeStatus.UNMERGED, 1)
    separate(Seq("Rex Re", "Rex Ree"), MergeStatus.UNMERGED, 1)
    assertEquals(byName("Cal Co").conflictDecisionCount, 1L)
    assertEquals(byName("Rex Re").rejectedDecisionCount, 1L)
    // Merge-graph edges are ACCEPTED links only: 6 in the shared fixture (Dan Dee 1, Xi Xu 2, Oz
    // Ode 3) plus Hal Hom 2, Sam Su 2, Ida Id 1, Ivy Iv 1, Ola Ol 1. A CONFLICT edge would add Cal
    // Co - Cal Coe and Xi Xu - Xi Xu 0002; a REJECTED edge would add Rex Re - Rex Ree and Dan Dee.
    assertEquals(counter("mergeGraphEdges"), 13L)
  }

  test("every merge status is counted; researchers and RESOLVES_TO cover every name") {
    val expected = Map(
      MergeStatus.UNMERGED -> 17L,
      MergeStatus.MERGED -> 3L,
      MergeStatus.REJECTED_OVERSIZE -> 1L,
      MergeStatus.REJECTED_CONFLICT -> 1L,
      MergeStatus.REJECTED_ID_CONFLICT -> 2L,
      MergeStatus.REJECTED_HOMONYM -> 1L
    )
    assertEquals(MergeStatus.values.map(s => s -> counter(s"mergeClusters.$s")).toMap, expected)
    // 22 shared names + 16 new; 21 shared researchers + 13 new (Sam Su and Ola Ol merge 5 into 2).
    assertEquals(counter("researchers"), 34L)
    assertEquals(resolutionByName.size, 38)
    assertEquals(result.ledger.failedInvariants, Vector.empty)
  }

  test("mergeGuard applies the guards in the ruled order") {
    val spark = SparkTestSession.spark
    // (clusterSize, conflictCount, orcidCount, homonymNumberCount) -> expected status
    val cases = Seq(
      (1, 1L, 2L, 2L) -> MergeStatus.UNMERGED,
      (4, 1L, 2L, 2L) -> MergeStatus.REJECTED_OVERSIZE,
      (3, 1L, 2L, 2L) -> MergeStatus.REJECTED_CONFLICT,
      (3, 0L, 2L, 2L) -> MergeStatus.REJECTED_ID_CONFLICT,
      (3, 0L, 1L, 2L) -> MergeStatus.REJECTED_HOMONYM,
      (3, 0L, 1L, 1L) -> MergeStatus.MERGED,
      (2, 0L, 0L, 0L) -> MergeStatus.MERGED
    )
    val schema = StructType(
      Seq(
        StructField("clusterSize", IntegerType),
        StructField("conflictCount", LongType),
        StructField("orcidCount", LongType),
        StructField("homonymNumberCount", LongType)
      )
    )
    val rows = cases.map { case ((s, c, o, h), _) => Row(s, c, o, h) }
    val df = spark.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)
    val got = df.select(IdentityJob.mergeGuard(3)).collect().map(_.getString(0)).toSeq
    assertEquals(got, cases.map(_._2.toString))
  }
