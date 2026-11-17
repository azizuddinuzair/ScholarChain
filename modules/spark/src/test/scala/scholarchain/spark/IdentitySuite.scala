package scholarchain.spark

import org.apache.spark.sql.Row

import scholarchain.core.model.*

import GraphFixture.*
import FixtureRun.{counter, lbl, table}

/** Job 1 on the fixture: identity merges, guards, decision counts, external IDs, RESOLVES_TO,
  * AUTHORED, and the Work, Venue, Topic, and Institution nodes. Expected values are hand-computed
  * from the fixture listing in [[GraphFixture]].
  */
class IdentitySuite extends SparkSuite:
  private lazy val researchers: Map[String, Row] =
    table("nodes/type=researcher").map(r => lbl(r.getAs[String]("researcherId")) -> r).toMap
  private lazy val resolutions: Map[String, Row] =
    table("edges/type=resolves-to").map(r => r.getAs[String]("mentionId") -> r).toMap

  private def rec(l: String): CanonicalResearcher = RecordRows.researcher(researchers(l))
  private def counts(c: CanonicalResearcher): (Long, Long, Long, Long) =
    (
      c.acceptedDecisionCount,
      c.unresolvedDecisionCount,
      c.conflictDecisionCount,
      c.rejectedDecisionCount
    )

  test("22 DBLP person names resolve to 21 researchers with the expected IDs") {
    assertEquals(researchers.size, 21)
    assertEquals(researchers.keySet, label.values.toSet)
    assertEquals(counter("researchers"), 21L)
    assertEquals(counter("dblpMentions"), 34L)
  }

  test(
    "an ACCEPTED link merges two DBLP names; an internal REJECTED pair is counted, not blocking"
  ) {
    val d = rec("D")
    assertEquals(d.researcherId, scId("Dan Dee"))
    assertEquals(d.mergeStatus, MergeStatus.MERGED)
    assertEquals(d.dblpPersonNames, Vector("Dan Dee", "Dan Dee 0001"))
    assertEquals(d.mergeClusterSize, 2)
    assertEquals(d.internalRejectedPairCount, 1L)
    assertEquals(counts(d), (1L, 0L, 0L, 1L))
    assertEquals(d.identityStatus, MatchOutcome.ACCEPTED)
    assertEqualsDouble(d.identityConfidence, 0.95, 1e-12)
    assertEquals(d.displayName, "Dan Dee")
    assertEquals(
      d.mentionIds,
      Vector(w(5).mention(1), w(6).mention(1), w(7).mention(1), w(7).mention(2)).sorted
    )
    assertEquals(counter("mergeClusters.MERGED"), 1L)
    assertEquals(counter("mergedResearchersWithInternalRejectedPair"), 1L)
  }

  test("an UNRESOLVED decision does not merge") {
    for l <- Seq("U", "U2") do
      val u = rec(l)
      assertEquals(u.mergeStatus, MergeStatus.UNMERGED)
      assertEquals(u.mergeClusterSize, 1)
      assertEquals(counts(u), (0L, 1L, 0L, 0L))
      assertEquals(u.identityStatus, MatchOutcome.UNRESOLVED)
    assertNotEquals(rec("U").researcherId, rec("U2").researcherId)
  }

  test("an LLM-adjudicated ACCEPTED decision counts as UNRESOLVED and does not merge") {
    for l <- Seq("L", "L1") do
      val r = rec(l)
      assertEquals(r.mergeStatus, MergeStatus.UNMERGED)
      assertEquals(counts(r), (0L, 1L, 0L, 0L))
      assertEquals(r.identityStatus, MatchOutcome.UNRESOLVED)
    val m = RecordRows.mentionResolution(resolutions(w(14).mention(0)))
    assertEquals(m.acceptedMatchPaths, Vector.empty)
    assertEquals(m.unresolvedDecisionCount, 1L)
    assertEquals(counter("researcherDecisionsLlmAdjudicatedTreatedUnresolved"), 1L)
  }

  test("a cluster joined by a CONFLICT decision is not merged (REJECTED_CONFLICT)") {
    val expected = Map(
      "X" -> ((1L, 0L, 1L, 0L), MatchOutcome.CONFLICT),
      "X1" -> ((2L, 0L, 0L, 0L), MatchOutcome.ACCEPTED),
      "X2" -> ((1L, 0L, 1L, 0L), MatchOutcome.CONFLICT)
    )
    expected.foreach { case (l, (c, status)) =>
      val x = rec(l)
      assertEquals(x.mergeStatus, MergeStatus.REJECTED_CONFLICT, l)
      assertEquals(x.mergeClusterSize, 3, l)
      assertEquals(x.dblpPersonNames.size, 1, l)
      assertEquals(counts(x), c, l)
      assertEquals(x.identityStatus, status, l)
    }
    assertEquals(counter("mergeClusters.REJECTED_CONFLICT"), 1L)
  }

  test("a cluster larger than maxMergeClusterSize is not merged (REJECTED_OVERSIZE)") {
    val accepted = Map("O" -> 1L, "O1" -> 2L, "O2" -> 2L, "O3" -> 1L)
    accepted.foreach { (l, a) =>
      val o = rec(l)
      assertEquals(o.mergeStatus, MergeStatus.REJECTED_OVERSIZE, l)
      assertEquals(o.mergeClusterSize, 4, l)
      assertEquals(o.acceptedDecisionCount, a, l)
    }
    assertEquals(counter("mergeClusters.REJECTED_OVERSIZE"), 1L)
    assertEquals(counter("namesInOversizeClusters"), 4L)
    assertEquals(counter("mentionsInOversizeClusters"), 4L)
    assertEquals(counter("mergeClusters.UNMERGED"), 13L)
  }

  test("merge-cluster size histogram and homonym-link counters") {
    assertEquals(counter("mergeClusterSizeHistogram.1-1"), 13L)
    assertEquals(counter("mergeClusterSizeHistogram.2-2"), 1L)
    assertEquals(counter("mergeClusterSizeHistogram.3-5"), 2L)
    assertEquals(counter("mergeClusterSizeHistogram.6-10"), 0L)
    // Xi Xu 0001-0002, Oz Ode 0001-0002, Oz Ode 0002-0003; Dan Dee has no homonym number.
    assertEquals(counter("acceptedLinksBetweenTwoHomonymNames"), 3L)
    assertEquals(counter("mergedClustersWithTwoHomonymNames"), 0L)
  }

  test("merge graph: ACCEPTED links only; the repair-01 guards decide no shared-fixture cluster") {
    // Dan Dee 1, Xi Xu 2, Oz Ode 3. The Xi Xu CONFLICT, the Dan Dee REJECTED pair, the LLM path,
    // and the UNRESOLVED Uma Un pair add no edge.
    assertEquals(counter("mergeGraphEdges"), 6L)
    assertEquals(counter("mergeClusters.REJECTED_ID_CONFLICT"), 0L)
    assertEquals(counter("mergeClusters.REJECTED_HOMONYM"), 0L)
    // Xi Xu (CONFLICT first) and Oz Ode (OVERSIZE first) hold two homonym numbers.
    assertEquals(counter("mergeClustersWithTwoHomonymNumbers"), 2L)
    assertEquals(counter("mergeClustersWithTwoOrcids"), 0L)
    assertEquals(counter("namesByMergeStatus.MERGED"), 2L)
    assertEquals(counter("namesByMergeStatus.UNMERGED"), 13L)
    assert(FixtureRun.result.ledger.invariantResult("mergedClustersHaveOneHomonymNumber").passed)
    assert(FixtureRun.result.ledger.invariantResult("mergedResearchersHaveAtMostOneOrcid").passed)
  }

  test("ACCEPTED links to a profile or an external mention attach IDs and merge nothing") {
    val a1 = rec("A1")
    assertEquals(a1.researcherId, s"orcid:$AnnOrcid")
    assertEquals(a1.externalIds, Vector(ExternalId("ORCID", AnnOrcid)))
    assertEquals(a1.orcid, Some(AnnOrcid))
    assertEquals(a1.institutionIds, Vector(InstitutionId))
    assertEquals(a1.mergeStatus, MergeStatus.UNMERGED)
    val c1 = rec("C1")
    assertEquals(c1.researcherId, s"orcid:$CyOneOrcid") // from the DBLP mention's ORCID
    val c2 = rec("C2")
    assertEquals(c2.researcherId, s"openalex:$CyTwoOpenAlex")
    assertEquals(c2.openAlexAuthorId, Some(CyTwoOpenAlex))
    assertEquals(c2.mergeStatus, MergeStatus.UNMERGED)
    assertEquals(counter("acceptedProfileLinks"), 1L)
    assertEquals(counter("acceptedExternalMentionLinks"), 1L)
  }

  test("an ACCEPTED link between two mentions of one DBLP name counts once and merges nothing") {
    val a2 = rec("A2")
    assertEquals(a2.mergeStatus, MergeStatus.UNMERGED)
    assertEquals(counts(a2), (1L, 0L, 0L, 0L))
    assertEquals(a2.mentionIds.size, 2)
  }

  test(
    "RESOLVES_TO: one record per DBLP mention, merged mentions resolve to the merged researcher"
  ) {
    assertEquals(resolutions.size, 34)
    val merged = RecordRows.mentionResolution(resolutions(w(6).mention(1)))
    assertEquals(lbl(merged.researcherId), "D")
    assertEquals(merged.dblpPersonName, "Dan Dee 0001")
    assertEquals(merged.resolutionPath, ResolutionPath.ACCEPTED_LINK_MERGE)
    assertEqualsDouble(merged.confidence, 0.95, 1e-12)
    assertEquals(merged.acceptedMatchPaths, Vector(MatchPath.PROBABILISTIC))
    val rejectedOnly = RecordRows.mentionResolution(resolutions(w(7).mention(2)))
    assertEquals(rejectedOnly.acceptedMatchPaths, Vector.empty)
    assertEquals(rejectedOnly.rejectedDecisionCount, 1L)
    assertEquals(rejectedOnly.resolutionStatus, MatchOutcome.ACCEPTED)
    val oversize = RecordRows.mentionResolution(resolutions(w(12).mention(1)))
    assertEquals(oversize.resolutionPath, ResolutionPath.DBLP_PERSON_NAME)
    assertEquals(oversize.mergeStatus, MergeStatus.REJECTED_OVERSIZE)
    assertEqualsDouble(oversize.confidence, 1.0, 0.0)
    val annProfile = RecordRows.mentionResolution(resolutions(w(1).mention(0)))
    assertEquals(annProfile.acceptedMatchPaths, Vector(MatchPath.EXACT_ID))
  }

  test("AUTHORED: one edge per mention, every edge points to an existing Researcher and Work") {
    val authored = table("edges/type=authored")
    assertEquals(authored.size, 34)
    val researcherIds = researchers.values.map(_.getAs[String]("researcherId")).toSet
    val workIds = table("nodes/type=work").map(_.getAs[String]("workId")).toSet
    assert(authored.forall(r => researcherIds(r.getAs[String]("researcherId"))))
    assert(authored.forall(r => workIds(r.getAs[String]("workId"))))
    // W07 has two mentions of the merged researcher: two AUTHORED edges, one work.
    val w07 = authored
      .filter(_.getAs[String]("workId") == workId(7))
      .map(r => lbl(r.getAs[String]("researcherId")))
    assertEquals(w07.sorted, Vector("D", "D", "D1"))
    assert(FixtureRun.result.ledger.invariantResult("authoredPointsToResearcher").passed)
    assert(FixtureRun.result.ledger.invariantResult("authoredPointsToWork").passed)
  }

  test(
    "Work, Venue, Topic, and Institution nodes: topics and institutions only from ACCEPTED links"
  ) {
    val works = table("nodes/type=work").map(RecordRows.work).map(r => r.workId -> r).toMap
    assertEquals(works.size, 14)
    assertEquals(works(workId(1)).topicIds, Vector(TopicId))
    assertEquals(works.values.count(_.topicIds.nonEmpty), 1)
    assertEquals(works(workId(9)).year, None)
    // W08's work ID also appears on a second, author-less record with a smaller DBLP key: the node
    // keeps the record its team was built from, and the dropped record is counted.
    assertEquals(works(workId(8)).sourceRecordId, w(8).key)
    assertEquals(works(workId(8)).year, Some(2003))
    assertEquals(counter("duplicateWorkRecordsDropped"), 1L)
    assert(FixtureRun.result.ledger.invariantResult("workIdsDistinct").passed)
    assertEquals(table("nodes/type=topic").map(_.getAs[String]("topicId")), Vector(TopicId))
    assertEquals(
      table("nodes/type=institution").map(_.getAs[String]("institutionId")),
      Vector(InstitutionId)
    )
    assertEquals(
      table("nodes/type=venue").map(_.getAs[String]("venueId")),
      Vector("dblp-venue:conf/fx")
    )
    assertEquals(counter("worksWithTopic"), 1L)
    assertEquals(counter("researchersWithInstitution"), 1L)
  }

  test("homonym links on the fixture: three ACCEPTED links join different numbers, none the same") {
    // Xi Xu 0001 - Xi Xu 0002 (in a CONFLICT cluster), Oz Ode 0001 - Oz Ode 0002 and Oz Ode 0002 -
    // Oz Ode 0003 (in the oversize cluster). No MERGED cluster holds two numbered names.
    assertEquals(counter("acceptedHomonymLinksDifferentNumbers"), 3L)
    assertEquals(counter("acceptedHomonymLinksSameNumber"), 0L)
    assertEquals(counter("mergedClustersWithHomonymSameNumber"), 0L)
    assertEquals(counter("mergedClustersWithHomonymDifferentNumbers"), 0L)
    assertEquals(
      FixtureRun.result.ledger.notes.toMap.get("homonymLinkDifferentNumbersExample1"),
      Some("Oz Ode 0001 <-> Oz Ode 0002")
    )
  }

  test(
    "homonym split: same number with another spelling vs different numbers, links and clusters"
  ) {
    val spark = SparkTestSession.spark
    def df(cols: (String, String), rows: Seq[(String, String)]) =
      spark.createDataFrame(
        spark.sparkContext.parallelize(rows.map((a, b) => Row(a, b)), 2),
        org.apache.spark.sql.types.StructType(
          Seq(
            org.apache.spark.sql.types.StructField(cols._1, org.apache.spark.sql.types.StringType),
            org.apache.spark.sql.types.StructField(cols._2, org.apache.spark.sql.types.StringType)
          )
        )
      )
    val links = df(
      ("nameS", "nameT"),
      Seq(
        ("Chee-Wei Tan 0001", "Chee Wei Tan 0001"),
        ("Chee Wei Tan 0001", "Chee-Wei Tan 0001"),
        ("Wei Wang 0001", "Wei Wang 0002"),
        ("Wei Wang 0003", "Wei Wang 0002")
      )
    )
    val merged = df(
      ("researcherKey", "name"),
      Seq(
        ("Chee Wei Tan 0001", "Chee Wei Tan 0001"),
        ("Chee Wei Tan 0001", "Chee-Wei Tan 0001"),
        ("Chee Wei Tan 0001", "C. W. Tan"),
        ("Wei Wang 0001", "Wei Wang 0001"),
        ("Wei Wang 0001", "Wei Wang 0002"),
        ("Ann Lee", "Ann Lee"),
        ("Ann Lee", "Ann Lee 0007")
      )
    )
    val ledger = new RunLedger
    IdentityJob.homonymSplit(links, merged, ledger)
    assertEquals(ledger.counter("acceptedHomonymLinksSameNumber"), 2L)
    assertEquals(ledger.counter("acceptedHomonymNamePairsSameNumber"), 1L)
    assertEquals(ledger.counter("acceptedHomonymLinksDifferentNumbers"), 2L)
    assertEquals(ledger.counter("acceptedHomonymNamePairsDifferentNumbers"), 2L)
    // Ann Lee + Ann Lee 0007 has one numbered name only: neither class.
    assertEquals(ledger.counter("mergedClustersWithHomonymSameNumber"), 1L)
    assertEquals(ledger.counter("mergedClustersWithHomonymDifferentNumbers"), 1L)
    val notes = ledger.notes.toMap
    assertEquals(notes("homonymLinkSameNumberExample1"), "Chee Wei Tan 0001 <-> Chee-Wei Tan 0001")
    assertEquals(notes("homonymLinkDifferentNumbersExample2"), "Wei Wang 0002 <-> Wei Wang 0003")
    assertEquals(notes("mergedClusterDifferentNumbersExample1"), "Wei Wang 0001 | Wei Wang 0002")
    assertEquals(
      notes("mergedClusterSameNumberExample1"),
      "C. W. Tan | Chee Wei Tan 0001 | Chee-Wei Tan 0001"
    )
  }

  test("the J06 and J08 decoys are never read, and the input counts match run-outputs.json") {
    // The decoys are malformed JSON read with FAILFAST: any read of them would have failed the run.
    assert(FixtureRun.result.ledger.invariantResult("inputCountsMatchHadoopRunOutputs").passed)
    assertEquals(counter("coauthorInput.J07MentionTeams"), 14L)
    assertEquals(
      FixtureRun.result.ledger.notes.toMap.get("coauthorInput"),
      Some(GraphInputs.HadoopOutputs.Teams)
    )
  }
