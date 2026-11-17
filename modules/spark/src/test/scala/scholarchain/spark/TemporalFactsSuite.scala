package scholarchain.spark

import scholarchain.core.model.*

import GraphFixture.*
import FixtureRun.{lbl, table}

/** Jobs 9 and 10 on the fixture: the per-window trend table, per-researcher deltas between the
  * consecutive dated windows w2000 -> w2010, and the semantic-context fact records. Hand-computed
  * from [[GraphFixture]].
  *
  * Team sizes (distinct researchers) of the dated works: W01 3, W02 4, W03 3, W04 3, W05 2, W06 2,
  * W07 2 (Dan Dee twice), W08 1, W10 2, W11 3, W12 2, W13 2, W14 2; W09 has no year.
  */
class TemporalFactsSuite extends SparkSuite:
  private lazy val trend =
    table("metrics/type=temporal-trend")
      .map(RecordRows.temporalTrend)
      .map(t => t.windowId -> t)
      .toMap

  test("trend table: researchers, works, edges, team sizes, components, communities, coreness") {
    val all = trend("all-years")
    assertEquals(
      (
        all.researcherCount,
        all.workCount,
        all.authoredEdgeCount,
        all.coauthorEdgeCount,
        all.maxTeamSize
      ),
      (21L, 13L, 32L, 19L, 4L)
    )
    assertEqualsDouble(all.meanTeamSize, 31.0 / 13.0, 1e-12)
    assertEqualsDouble(all.largestComponentFraction, 7.0 / 21.0, 1e-12)
    assertEquals(all.communityCount, 9L)
    // Coreness sum: 4 x 3 + 3 x 2 + D, D1 + 0 + U, U2 + X's 3 x 2 + 4 O's + L, L1 = 34.
    assertEqualsDouble(all.meanCoreness, 34.0 / 21.0, 1e-12)
    assertEquals(all.yearlessWorksExcluded, 1L)

    val w2000 = trend("w2000")
    // Works W01, W02, W05, W08; mentions 3 + 4 + 2 + 1.
    assertEquals(
      (
        w2000.researcherCount,
        w2000.workCount,
        w2000.authoredEdgeCount,
        w2000.coauthorEdgeCount,
        w2000.maxTeamSize,
        w2000.communityCount
      ),
      (7L, 4L, 10L, 7L, 4L, 3L)
    )
    assertEqualsDouble(w2000.meanTeamSize, 2.5, 1e-12)
    assertEqualsDouble(w2000.largestComponentFraction, 4.0 / 7.0, 1e-12)
    assertEqualsDouble(w2000.meanCoreness, 2.0, 1e-12)

    val w2010 = trend("w2010")
    // Works W03, W04, W06, W07, W10 to W14; mentions 3+3+2+3+2+3+2+2+2 = 22; team sizes sum 21.
    assertEquals(
      (
        w2010.researcherCount,
        w2010.workCount,
        w2010.authoredEdgeCount,
        w2010.coauthorEdgeCount,
        w2010.maxTeamSize,
        w2010.communityCount
      ),
      (17L, 9L, 22L, 13L, 3L, 7L)
    )
    assertEqualsDouble(w2010.meanTeamSize, 21.0 / 9.0, 1e-12)
    assertEqualsDouble(w2010.meanCoreness, 24.0 / 17.0, 1e-12)
    assertEquals(trend.keySet, Set("all-years", "w2000", "w2010"))
  }

  test("deltas: the top 5 by all-years C_r across w2000 -> w2010, absent windows as None") {
    val deltas =
      table("metrics/type=researcher-temporal-delta").map(RecordRows.researcherTemporalDelta)
    // C_r all-years: B 5, then C_r 3 by ID: C2, C1, A1, A3 (A2 is sixth).
    assertEquals(
      deltas.map(d => d.allYearsRank -> lbl(d.researcherId)).sortBy(_._1),
      Vector(1 -> "B", 2 -> "C2", 3 -> "C1", 4 -> "A1", 5 -> "A3")
    )
    assert(deltas.forall(d => d.fromWindowId == "w2000" && d.toWindowId == "w2010"))
    def of(l: String) = deltas.find(d => lbl(d.researcherId) == l).get
    assertEquals(of("B").from, Some(TemporalPoint(3, 3.0, 3, Some(3), Some(0.0), true)))
    assertEquals(of("B").to, Some(TemporalPoint(2, 2.0, 2, Some(2), Some(0.0), true)))
    assertEquals(of("C2").from, None)
    assertEquals(of("C2").to, Some(TemporalPoint(3, 2.0, 2, Some(2), Some(0.0), true)))
    assertEquals(of("A1").from, Some(TemporalPoint(3, 2.5, 3, Some(3), Some(0.0), true)))
    assertEquals(of("A1").to, None)
    assertEquals(of("A3").from, of("A1").from)
  }

  private lazy val researcherFacts =
    table("semantic-summaries/type=researcher-fact").map(RecordRows.researcherFact)

  private def rf(windowId: String, l: String) =
    researcherFacts.find(f => f.windowId == windowId && lbl(f.researcherId) == l).get

  test("researcher facts: top coauthors, venues, representative works, topics, institutions") {
    val venue = "dblp-venue:conf/fx"
    val b = rf("all-years", "B")
    // Five coauthors with one joint work each; cap 2 -> the two smallest IDs, C2 and C1.
    assertEquals(
      b.topCoauthors,
      Vector(CoauthorCount(idOfLabel("C2"), 1), CoauthorCount(idOfLabel("C1"), 1))
    )
    assertEquals(b.topVenues, Vector(RefCount(venue, 2)))
    assertEquals(b.representativeWorkIds, Vector(workId(4), workId(2)))
    assertEquals(
      (b.topicIds, b.displayName, b.publicationCount, b.coreness),
      (Vector.empty, "Bo Bridge", 2L, Some(3))
    )
    val a1 = rf("all-years", "A1")
    // A2 and A3 have two joint works each (A3 < A2), B one.
    assertEquals(
      a1.topCoauthors,
      Vector(CoauthorCount(idOfLabel("A3"), 2), CoauthorCount(idOfLabel("A2"), 2))
    )
    assertEquals(a1.representativeWorkIds, Vector(workId(2), workId(1)))
    // W01 has topic T1 through the ACCEPTED OpenAlex work link; Ann One's institution comes from
    // her ACCEPTED ORCID profile link.
    assertEquals((a1.topicIds, a1.institutionIds), (Vector(TopicId), Vector(InstitutionId)))
    val researcherNode = table("nodes/type=researcher")
      .map(RecordRows.researcher)
      .find(_.researcherId == a1.researcherId)
      .get
    assertEquals(a1.externalIds, researcherNode.externalIds)
    assert(a1.externalIds.exists(_.value.contains(AnnOrcid)), a1.externalIds.toString)
    val d = rf("all-years", "D")
    assertEquals(d.dblpPersonNames, Vector("Dan Dee", "Dan Dee 0001"))
    assertEquals(d.topCoauthors, Vector(CoauthorCount(idOfLabel("D1"), 3)))
    assertEquals(rf("all-years", "S").topCoauthors, Vector.empty)
    assert(!researcherFacts.exists(f => f.windowId == "w2010" && lbl(f.researcherId) == "A1"))
    assertEquals(researcherFacts.size, 21 + 7 + 17)
  }

  test("community facts: top members by C_r, venues, works, topics, cross edges") {
    val facts = table("semantic-summaries/type=community-fact").map(RecordRows.communityFact)
    val communities = table("metrics/type=community").map(RecordRows.community)
    def cf(label: String) =
      val id = communities
        .find(c => c.windowId == "all-years" && lbl(c.labelResearcherId) == label)
        .get
        .communityId
      facts.find(f => f.windowId == "all-years" && f.communityId == id).get
    val c = cf("C2")
    assertEquals(
      c.topMembers,
      Vector(MemberDegree(idOfLabel("B"), 5), MemberDegree(idOfLabel("C2"), 3))
    )
    assertEquals(c.topVenues, Vector(RefCount("dblp-venue:conf/fx", 3)))
    assertEquals(
      (c.representativeWorkIds, c.topicIds, c.memberCount, c.crossCommunityEdgeCount),
      (Vector(workId(4), workId(3)), Vector.empty, 4L, 3L)
    )
    val a = cf("A1")
    assertEquals(
      a.topMembers,
      Vector(MemberDegree(idOfLabel("A1"), 3), MemberDegree(idOfLabel("A3"), 3))
    )
    assertEquals(
      (a.representativeWorkIds, a.topicIds, a.crossCommunityEdgeCount),
      (Vector(workId(2), workId(1)), Vector(TopicId), 3L)
    )
    assertEquals(facts.size, 9 + 3 + 7)
  }

  test("path facts mirror the path evidence with display names, totals, and years") {
    val facts = table("semantic-summaries/type=path-fact").map(RecordRows.pathFact)
    val f =
      facts.find(p => lbl(p.sourceResearcherId) == "C3" && lbl(p.targetResearcherId) == "A2").get
    assertEquals(f.displayNames, Vector("Cy Three", "Cy Two", "Bo Bridge", "Ann Two"))
    assertEquals(
      (f.totalJointPublicationCount, f.firstCollaborationYear, f.lastCollaborationYear),
      (3L, Some(2009), Some(2012))
    )
    assertEquals(f.representativeWorkIds, Vector(workId(3), workId(4), workId(2)))
    val none = facts.find(p => lbl(p.sourceResearcherId) == "S").get
    assertEquals(
      (none.status, none.totalJointPublicationCount, none.displayNames),
      (PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH, 0L, Vector.empty)
    )
    assertEquals(facts.size, table("path-evidence").size)
  }

  test("work facts: one per window containing the year; authors distinct in position order") {
    val facts = table("semantic-summaries/type=work-fact").map(RecordRows.workFact)
    assertEquals(
      facts.groupBy(_.windowId).view.mapValues(_.size).toMap,
      Map("all-years" -> 13, "w2000" -> 4, "w2010" -> 9)
    )
    val w07 = facts.find(f => f.workId == workId(7) && f.windowId == "all-years").get
    // Di One, Dan Dee, Dan Dee 0001: the two Dan Dee mentions are one researcher.
    assertEquals(
      (w07.authorResearcherIds.map(lbl), w07.teamSize, w07.year),
      (Vector("D1", "D"), 2, 2015)
    )
    val w01 = facts.find(f => f.workId == workId(1) && f.windowId == "w2000").get
    assertEquals(
      (w01.topicIds, w01.authorResearcherIds.map(lbl), w01.title),
      (Vector(TopicId), Vector("A1", "A2", "A3"), "Fixture work 1")
    )
    assert(!facts.exists(_.workId == workId(9)))
  }
