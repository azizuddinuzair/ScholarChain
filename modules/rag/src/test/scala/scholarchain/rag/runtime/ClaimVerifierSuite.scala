package scholarchain.rag.runtime

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{
  AbstentionReason,
  Assertion,
  ClaimType,
  DraftClaim,
  QueryEvidence,
  QueryEvidenceBundle,
  QueryEvidenceType,
  QueryOperation,
  VerificationStatus
}
import scholarchain.rag.runtime.answer.*
import scholarchain.rag.runtime.plan.{AnalysisShape, PlannerSettings}
import scholarchain.rag.runtime.retrieval.SemanticContextAgent

import GraphFixture.*
import WorkflowFixture.*

/** ClaimVerificationAgent mutation tests: each fabricated or altered claim must be flagged with its
  * finding code (so removing a check makes its test fail), and correct claims verify.
  */
class ClaimVerifierSuite extends munit.FunSuite:
  private val windows = PlannerSettings.from(config).windows.windowIds.toSet
  private val windowYears = PlannerSettings.from(config).windows.yearRanges
  private val verifier = ClaimVerificationAgent(VerifierSettings(windows, All, windowYears))
  private val V = VerificationStatus

  private lazy val pathBundle: QueryEvidenceBundle =
    val s = setup(label = "verifier-path")
    s.workflow
      .answer(
        request(
          "qry-path",
          Vector(QueryOperation.SHORTEST_PATH),
          Vector("Ada Lovelace", "Alan Turing")
        )
      )
      .toOption
      .get
      .bundle
      .get

  private lazy val rankResult =
    val s = setup(label = "verifier-rank")
    s.workflow
      .answer(
        request(
          "qry-rank",
          k = Some(3),
          analysis = AnalysisShape(
            Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT),
            true,
            false,
            false,
            false
          )
        )
      )
      .toOption
      .get

  private lazy val communityBundle: QueryEvidenceBundle =
    val s = setup(withSemantic = true, label = "verifier-community")
    s.workflow
      .answer(
        request(
          "qry-comm",
          Vector(QueryOperation.COMMUNITY_LOOKUP, QueryOperation.SEMANTIC_EXPLANATION),
          Vector("Ada Lovelace")
        )
      )
      .toOption
      .get
      .bundle
      .get

  private def path: QueryEvidence =
    pathBundle.graphEvidence.find(_.evidenceType == QueryEvidenceType.PATH).get

  private def metric(b: QueryEvidenceBundle, id: String): QueryEvidence =
    b.graphEvidence
      .find(e => e.evidenceType == QueryEvidenceType.METRIC_RECORD && e.subjectIds == Vector(id))
      .get

  /** Bundle of a RESEARCHER_PROFILE request naming "Wei Wang" (AMBIGUOUS: Wei1, Wei2) and "Ada
    * Lovelace" (RESOLVED): Ada's metrics and coauthor edges (Grace, Wei1) plus both identity items.
    */
  private lazy val ambiguousBundle: QueryEvidenceBundle =
    val s = setup(label = "verifier-amb")
    s.workflow
      .answer(
        request(
          "qry-amb2",
          Vector(QueryOperation.RESEARCHER_PROFILE),
          Vector("Wei Wang", "Ada Lovelace")
        )
      )
      .toOption
      .get
      .bundle
      .get

  private def ambiguousItem: QueryEvidence =
    ambiguousBundle.graphEvidence
      .find(e => e.evidenceType == QueryEvidenceType.IDENTITY_RESOLUTION && e.subjectIds.size > 1)
      .get

  private def edge(b: QueryEvidenceBundle, x: String, y: String): QueryEvidence =
    b.graphEvidence
      .find(e =>
        e.evidenceType == QueryEvidenceType.COAUTHOR_EDGE && e.subjectIds.toSet == Set(x, y)
      )
      .get

  /** The primary ranking of `rankResult` (RANK_RESEARCHERS by distinct coauthor count). */
  private val PrimaryMetric = Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT.toString)

  private def verify(
      c: DraftClaim,
      b: QueryEvidenceBundle,
      planWindow: String = All,
      topic: Option[String] = None,
      unresolved: Vector[String] = Vector.empty,
      primary: Option[String] = PrimaryMetric
  ) = verifier.verify(
    "claim-001",
    c,
    VerificationContext(b, planWindow, topic, unresolved, primary)
  )

  private def codes(c: scholarchain.core.runtime.AnswerClaim): Vector[String] =
    c.findings.map(_.takeWhile(_ != ':'))

  private def pathClaim(ids: Vector[String], extra: Vector[Assertion] = Vector.empty): DraftClaim =
    val p = path
    DraftClaim(
      s"The shortest path in window $All is ${ids.mkString(" -> ")} with 2 hops.",
      Vector(p.evidenceId),
      ClaimType.PATH,
      Vector(
        Assertion("pathResearcherIds", p.fields("pathResearcherIds"), p.evidenceId),
        Assertion("hopCount", "2", p.evidenceId),
        Assertion("windowId", All, p.evidenceId)
      ) ++ extra
    )

  test("a correct path claim is VERIFIED") {
    assertEquals(path.subjectIds, Vector(Ada, Grace, Alan))
    val c = verify(pathClaim(Vector(Ada, Grace, Alan)), pathBundle)
    assertEquals(c.status, V.VERIFIED, c.findings)
    assertEquals(c.findings, Vector.empty)
  }

  test("mutation: a fabricated number is flagged (uncovered, or conflicting when asserted)") {
    val p = path
    val uncovered = verify(
      pathClaim(Vector(Ada, Grace, Alan))
        .copy(text = s"The shortest path in window $All is $Ada -> $Grace -> $Alan with 3 hops."),
      pathBundle
    )
    assertEquals(uncovered.status, V.UNSUPPORTED)
    assert(codes(uncovered).contains("UNCOVERED_NUMBER"), uncovered.findings)
    val asserted = verify(
      DraftClaim(
        s"The path from $Ada has 3 hops.",
        Vector(p.evidenceId),
        ClaimType.PATH,
        Vector(
          Assertion("hopCount", "3", p.evidenceId),
          Assertion("subjectId", Ada, p.evidenceId)
        )
      ),
      pathBundle
    )
    assertEquals(asserted.status, V.CONFLICTING)
    assert(codes(asserted).contains("ASSERTION_VALUE_CONFLICT"))
  }

  test("mutation: a fabricated researcher ID is flagged") {
    val fake = RagFixturesIds.fake
    val p = path
    val c = verify(
      DraftClaim(
        s"Researcher $fake is on the path with 2 hops.",
        Vector(p.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(Assertion("hopCount", "2", p.evidenceId))
      ),
      pathBundle
    )
    assertEquals(c.status, V.UNSUPPORTED)
    assert(codes(c).contains("UNCOVERED_ID"), c.findings)
    val asserted = verify(
      DraftClaim(
        s"Researcher $fake is on the path.",
        Vector(p.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(Assertion("subjectId", fake, p.evidenceId))
      ),
      pathBundle
    )
    assertEquals(asserted.status, V.CONFLICTING)
  }

  test("mutation: a wrong path hop is flagged (off the path, wrong order, missing endpoint)") {
    // Off the path (repair 01, H4): Lonely is covered by Lonely's own METRIC_RECORD, so every
    // assertion passes and only PATH_HOP_NOT_ON_PATH can flag the claim. Without that check the
    // claim is VERIFIED, so this test pins it.
    val lonely = setup(label = "verifier-lonely").workflow
      .answer(
        request("qry-lonely", Vector(QueryOperation.RESEARCHER_PROFILE), Vector("Lonely Person"))
      )
      .toOption
      .get
      .bundle
      .get
    val lm = metric(lonely, Lonely)
    val withLonely = pathBundle.copy(graphEvidence = pathBundle.graphEvidence :+ lm)
    val offClaim =
      pathClaim(Vector(Ada, Lonely, Alan), Vector(Assertion("subjectId", Lonely, lm.evidenceId)))
    val off = verify(offClaim.copy(evidenceIds = offClaim.evidenceIds :+ lm.evidenceId), withLonely)
    assertEquals(off.status, V.CONFLICTING, off.findings)
    assertEquals(codes(off), Vector("PATH_HOP_NOT_ON_PATH"), off.findings)
    assert(off.findings.head.endsWith(Lonely))
    val swapped = verify(pathClaim(Vector(Ada, Alan, Grace)), pathBundle)
    assertEquals(swapped.status, V.CONFLICTING)
    assert(codes(swapped).contains("PATH_HOP_ORDER"), swapped.findings)
    val reversed = verify(pathClaim(Vector(Alan, Grace, Ada)), pathBundle)
    assertEquals(reversed.status, V.CONFLICTING)
    val truncated = verify(pathClaim(Vector(Ada, Grace)), pathBundle)
    assertEquals(truncated.status, V.UNSUPPORTED)
    assert(codes(truncated).contains("PATH_ENDPOINTS"), truncated.findings)
  }

  test("mutation: a wrong window is flagged") {
    val m = metric(rankResult.bundle.get, Ada)
    val asserted = verify(
      DraftClaim(
        s"Researcher $Ada has 2 distinct coauthors in window $Recent.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("distinctCoauthorCount", "2", m.evidenceId),
          Assertion("windowId", Recent, m.evidenceId),
          Assertion("subjectId", Ada, m.evidenceId)
        )
      ),
      rankResult.bundle.get
    )
    assertEquals(asserted.status, V.CONFLICTING)
    val unasserted = verify(
      DraftClaim(
        s"Researcher $Ada has 2 distinct coauthors in window $Recent.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("distinctCoauthorCount", "2", m.evidenceId),
          Assertion("subjectId", Ada, m.evidenceId)
        )
      ),
      rankResult.bundle.get
    )
    assertEquals(unasserted.status, V.UNSUPPORTED)
    assert(codes(unasserted).contains("UNCOVERED_WINDOW"))
    val right = verify(
      DraftClaim(
        s"Researcher $Ada has 2 distinct coauthors in window $All.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("distinctCoauthorCount", "2", m.evidenceId),
          Assertion("windowId", All, m.evidenceId),
          Assertion("subjectId", Ada, m.evidenceId)
        )
      ),
      rankResult.bundle.get
    )
    assertEquals(right.status, V.VERIFIED, right.findings)
  }

  test("mutation: a missing evidence ID is flagged, and a claim citing nothing is unsupported") {
    val ghost = "sc:evidence:" + "ab" * 32
    val c = verify(
      DraftClaim(
        s"Researcher $Ada has 2 distinct coauthors.",
        Vector(ghost),
        ClaimType.METRIC,
        Vector(Assertion("distinctCoauthorCount", "2", ghost))
      ),
      pathBundle
    )
    assertEquals(c.status, V.UNSUPPORTED)
    assert(codes(c).contains("MISSING_EVIDENCE_ID"))
    val none = verify(
      DraftClaim("The graph is interesting.", Vector.empty, ClaimType.EXPLANATION, Vector.empty),
      pathBundle
    )
    assertEquals(none.status, V.UNSUPPORTED)
    assert(codes(none).contains("NO_EVIDENCE"))
  }

  test("mutation: a topic claim without semantic evidence is flagged; a mistyped topic claim too") {
    val m = metric(rankResult.bundle.get, Ada)
    val noSemantic = verify(
      DraftClaim(
        s"Researcher $Ada is associated with distributed systems.",
        Vector(m.evidenceId),
        ClaimType.TOPIC_ASSOCIATION,
        Vector(Assertion("subjectId", Ada, m.evidenceId))
      ),
      rankResult.bundle.get,
      topic = Some("distributed systems")
    )
    assertEquals(noSemantic.status, V.UNSUPPORTED)
    assert(codes(noSemantic).contains("TOPIC_WITHOUT_SEMANTIC"))
    val mistyped = verify(
      DraftClaim(
        s"Researcher $Ada works on Distributed Systems.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(Assertion("subjectId", Ada, m.evidenceId))
      ),
      rankResult.bundle.get,
      topic = Some("distributed systems")
    )
    assertEquals(mistyped.status, V.UNSUPPORTED)
    assert(codes(mistyped).contains("TOPIC_CLAIM_MISTYPED"))
  }

  test("a topic claim citing semantic context verifies and carries the uncertainty label") {
    val b = communityBundle
    val sem = b.semanticEvidence.find(_.subjectIds == Vector(Ada)).get
    val c = verify(
      DraftClaim(
        s"Researcher $Ada is associated with the topic by vector similarity.",
        Vector(sem.evidenceId),
        ClaimType.TOPIC_ASSOCIATION,
        Vector(Assertion("subjectId", Ada, sem.evidenceId))
      ),
      b
    )
    assertEquals(c.status, V.VERIFIED, c.findings)
    assertEquals(c.label, Some(SemanticContextAgent.TopicLabel))
  }

  test("all-years community context presented as another window's community is UNSUPPORTED") {
    val b = communityBundle
    val sem = b.semanticEvidence
      .find(_.fields.get("contextLabel").contains(SemanticContextAgent.AllYearsCommunityLabel))
      .get
    def claim(text: String, window: String) = DraftClaim(
      text,
      Vector(sem.evidenceId),
      ClaimType.COMMUNITY,
      Vector(
        Assertion("subjectId", K1, sem.evidenceId),
        Assertion("windowId", All, sem.evidenceId)
      )
    )
    val misapplied = verify(
      claim(s"Community $K1 of window $Recent is described as programming pioneers.", Recent),
      b,
      planWindow = Recent
    )
    assertEquals(misapplied.status, V.UNSUPPORTED)
    assert(
      codes(misapplied).contains("ALL_YEARS_COMMUNITY_CONTEXT_MISAPPLIED"),
      misapplied.findings
    )
    val unlabelled = verify(
      claim(s"Community $K1 is described as programming pioneers.", Recent),
      b,
      planWindow = Recent
    )
    assertEquals(unlabelled.status, V.UNSUPPORTED)
    assert(codes(unlabelled).contains("ALL_YEARS_COMMUNITY_CONTEXT_MISAPPLIED"))
    val labelled = verify(
      claim(s"In $All community context, community $K1 is described as programming pioneers.", All),
      b,
      planWindow = Recent
    )
    assertEquals(labelled.status, V.VERIFIED, labelled.findings)
  }

  test("code-built ordering claims verify; a swapped ordering is CONFLICTING") {
    val r = rankResult
    assertEquals(
      r.orderings.map(_.metric),
      Vector(CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER)
    )
    val claims = OrderingClaims.build(r.orderings.head)
    assertEquals(claims.size, 1)
    val ok = verify(claims.head, r.bundle.get)
    assertEquals(ok.status, V.VERIFIED, ok.findings)
    val o = r.orderings.head
    assertEquals(o.positions.head.researcherId, Ada)
    // Swap the first two positions: values 5 then 2 become 2 then 5.
    val swapped = o.copy(positions =
      Vector(o.positions(1).copy(position = 1), o.positions(0).copy(position = 2)) ++
        o.positions.drop(2)
    )
    val bad = verify(OrderingClaims.build(swapped).head, r.bundle.get)
    assertEquals(bad.status, V.CONFLICTING)
    assert(codes(bad).contains("ORDER_CONTRADICTS_EVIDENCE"), bad.findings)
  }

  test("a RANKING claim out of rank order is CONFLICTING; in order it is still a multi-rank list") {
    val b = rankResult.bundle.get
    val rows = b.graphEvidence.filter(e => e.fields.contains("rank")).take(2)
    assertEquals(rows.size, 2)
    val (a, c) = (rows(0), rows(1))
    def claim(first: QueryEvidence, second: QueryEvidence) = DraftClaim(
      s"Ranked: ${first.subjectIds.head} (rank ${first.fields("rank")}), " +
        s"${second.subjectIds.head} (rank ${second.fields("rank")}).",
      Vector(first.evidenceId, second.evidenceId),
      ClaimType.RANKING,
      Vector(first, second).flatMap(e =>
        Vector(
          Assertion("rank", e.fields("rank"), e.evidenceId),
          Assertion("subjectId", e.subjectIds.head, e.evidenceId)
        )
      )
    )
    // Repair 02, H5: ranks of two researchers in one claim are not tied to one subject each by
    // a strict list (lists of ranks are not accepted), so the true order is UNSUPPORTED.
    val inOrder = verify(claim(a, c), b)
    assertEquals(inOrder.status, V.UNSUPPORTED, inOrder.findings)
    assert(codes(inOrder).contains("MULTI_SUBJECT_NUMBER"), inOrder.findings)
    val bad = verify(claim(c, a), b)
    assertEquals(bad.status, V.CONFLICTING)
    assert(codes(bad).contains("ORDER_CONTRADICTS_EVIDENCE"))
  }

  test("interpretive wording and claims without assertions are PARTIALLY_SUPPORTED with a label") {
    val m = metric(rankResult.bundle.get, Ada)
    val c = verify(
      DraftClaim(
        s"Researcher $Ada has the highest breadth with 2 distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("distinctCoauthorCount", "2", m.evidenceId),
          Assertion("subjectId", Ada, m.evidenceId)
        )
      ),
      rankResult.bundle.get
    )
    assertEquals(c.status, V.PARTIALLY_SUPPORTED)
    assertEquals(c.label, Some(ClaimVerificationAgent.PartialLabel))
    val noAssertion = verify(
      DraftClaim(
        "Breadth counts distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector.empty
      ),
      rankResult.bundle.get
    )
    assertEquals(noAssertion.status, V.PARTIALLY_SUPPORTED)
  }

  test("assembly shows only verified and labelled claim texts; removed claims are listed apart") {
    val m = metric(rankResult.bundle.get, Ada)
    val good = verify(
      DraftClaim(
        s"Researcher $Ada has 2 distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("distinctCoauthorCount", "2", m.evidenceId),
          Assertion("subjectId", Ada, m.evidenceId)
        )
      ),
      rankResult.bundle.get
    )
    val bad = verifier.verify(
      "claim-002",
      DraftClaim(
        s"Researcher $Ada has 77 distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(Assertion("subjectId", Ada, m.evidenceId))
      ),
      VerificationContext(rankResult.bundle.get, All, None)
    )
    val r = AnswerAssembler
      .assemble(
        "qry-x",
        Some(All),
        Vector(good, bad),
        Vector.empty[AbstentionReason],
        Vector.empty,
        Vector("note"),
        Vector.empty,
        Some(rankResult.bundle.get.bundleId),
        Run,
        Map("synthesis" -> "x"),
        Map("synthesis" -> "y")
      )
      .toOption
      .get
    assertEquals(r.answerText, good.text)
    assert(!r.answerText.contains("77 distinct"))
    assertEquals(r.removedClaims.map(_.claimId), Vector("claim-002"))
    assertEquals(r.removedClaims.head.status, V.UNSUPPORTED)
  }

  // ---- Repair 01, H1 (M1): ambiguous and unmatched names are never resolved inside a claim. ----

  test("H1 reviewer example: a claim citing the AMBIGUOUS identity item is UNSUPPORTED") {
    val amb = ambiguousItem
    assertEquals(amb.subjectIds.toSet, Set(Wei1, Wei2))
    assertEquals(amb.fields("resolutionStatus"), "AMBIGUOUS")
    val claim = DraftClaim(
      s"Wei Wang is $Wei1.",
      Vector(amb.evidenceId),
      ClaimType.IDENTITY,
      Vector(Assertion("subjectId", Wei1, amb.evidenceId))
    )
    // claim-verifier-v1 found nothing here (subjectId is one of the item's subjects): VERIFIED.
    val c = verify(claim, ambiguousBundle, unresolved = Vector("Wei Wang"))
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assert(codes(c).contains("IDENTITY_NOT_RESOLVED"), c.findings)
    assert(codes(c).contains("UNRESOLVED_NAME_IN_CLAIM"), c.findings)
    // The name check also reads the ambiguous item itself (no context names given).
    val fromBundle = verify(claim, ambiguousBundle)
    assert(codes(fromBundle).contains("UNRESOLVED_NAME_IN_CLAIM"), fromBundle.findings)
  }

  test("H1 variant: citing the AMBIGUOUS item without naming it is still UNSUPPORTED") {
    val amb = ambiguousItem
    val c = verify(
      DraftClaim(
        s"Researcher $Wei1 is the researcher the question asks about.",
        Vector(amb.evidenceId),
        ClaimType.IDENTITY,
        Vector(Assertion("subjectId", Wei1, amb.evidenceId))
      ),
      ambiguousBundle
    )
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    // Repair 02, H7: the item cannot support the claim (its assertion no longer passes, so Wei1 is
    // uncovered), and the IDENTITY claim selects a candidate.
    assert(codes(c).contains("IDENTITY_NOT_RESOLVED"), c.findings)
    assert(codes(c).contains("UNCOVERED_ID"), c.findings)
    assert(codes(c).contains("CANDIDATE_IDENTITY_SELECTED"), c.findings)
  }

  test("H1 variant: naming an AMBIGUOUS or NOT_FOUND name next to a true graph fact") {
    val e = edge(ambiguousBundle, Ada, Wei1)
    def claim(text: String) = DraftClaim(
      text,
      Vector(e.evidenceId),
      ClaimType.COAUTHORSHIP,
      Vector(Assertion("subjectId", Wei1, e.evidenceId), Assertion("subjectId", Ada, e.evidenceId))
    )
    // The edge is a true fact; only the name selects an identity for "Wei Wang".
    val named = verify(claim(s"Wei Wang ($Wei1) coauthored with $Ada."), ambiguousBundle)
    assertEquals(named.status, V.UNSUPPORTED, named.findings)
    assertEquals(codes(named), Vector("UNRESOLVED_NAME_IN_CLAIM"), named.findings)
    // Q1 (human ruling, repair 02 H7): a true edge reached through Ada's own retrieval, that uses
    // neither the ambiguous name nor identity wording, stays allowed.
    val plain = verify(claim(s"$Wei1 coauthored with $Ada."), ambiguousBundle)
    assertEquals(plain.status, V.VERIFIED, plain.findings)
    // NOT_FOUND names come from the context.
    val m = metric(rankResult.bundle.get, Ada)
    val notFound = verify(
      DraftClaim(
        s"Nobody Here is researcher $Ada, with 2 distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, m.evidenceId),
          Assertion("distinctCoauthorCount", "2", m.evidenceId)
        )
      ),
      rankResult.bundle.get,
      unresolved = Vector("Nobody Here")
    )
    assertEquals(notFound.status, V.UNSUPPORTED, notFound.findings)
    assertEquals(codes(notFound), Vector("UNRESOLVED_NAME_IN_CLAIM"), notFound.findings)
  }

  // ---- Repair 01, H2 (M2): values are bound to the entity the claim names. ----

  test("H2 reviewer example A: another researcher's value credited to the named one") {
    val b = rankResult.bundle.get
    val (ada, grace) = (metric(b, Ada), metric(b, Grace))
    assertEquals((ada.fields("publicationCount"), grace.fields("publicationCount")), ("10", "8"))
    // The reviewer's shape: subject and window from Ada's record, the number from Grace's.
    val c = verify(
      DraftClaim(
        s"Researcher $Ada has 8 publications in window $All.",
        Vector(ada.evidenceId, grace.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, ada.evidenceId),
          Assertion("publicationCount", "8", grace.evidenceId),
          Assertion("windowId", All, ada.evidenceId)
        )
      ),
      b
    )
    // claim-verifier-v1 pooled the coverage: VERIFIED.
    assertEquals(c.status, V.CONFLICTING, c.findings)
    assert(codes(c).contains("VALUE_FROM_OTHER_SUBJECT"), c.findings)
    assert(codes(c).contains("NUMBER_SUBJECT_MISMATCH"), c.findings)
    assert(codes(c).contains("SUBJECT_NOT_ASSERTED"), c.findings)
  }

  test("H2 variant: Grace's subject asserted too, or both researchers named; own value verifies") {
    val b = rankResult.bundle.get
    val (ada, grace) = (metric(b, Ada), metric(b, Grace))
    val assertions = Vector(
      Assertion("subjectId", Ada, ada.evidenceId),
      Assertion("subjectId", Grace, grace.evidenceId),
      Assertion("publicationCount", "8", grace.evidenceId)
    )
    val onlyAda = verify(
      DraftClaim(
        s"Researcher $Ada has 8 publications.",
        Vector(ada.evidenceId, grace.evidenceId),
        ClaimType.METRIC,
        assertions
      ),
      b
    )
    assertEquals(onlyAda.status, V.CONFLICTING, onlyAda.findings)
    assert(codes(onlyAda).contains("VALUE_FROM_OTHER_SUBJECT"), onlyAda.findings)
    // Both named, but the number follows Ada: it must be one of Ada's stored values.
    val both = verify(
      DraftClaim(
        s"Of researchers $Grace and $Ada, $Ada has 8 publications.",
        Vector(ada.evidenceId, grace.evidenceId),
        ClaimType.METRIC,
        assertions
      ),
      b
    )
    assertEquals(both.status, V.CONFLICTING, both.findings)
    assert(codes(both).contains("NUMBER_SUBJECT_MISMATCH"), both.findings)
    // Repair 02, H5: two researchers named, not a pair or path claim: the number is unsupported.
    assert(codes(both).contains("MULTI_SUBJECT_NUMBER"), both.findings)
    val own = verify(
      DraftClaim(
        s"Researcher $Grace has 8 publications.",
        Vector(grace.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Grace, grace.evidenceId),
          Assertion("publicationCount", "8", grace.evidenceId)
        )
      ),
      b
    )
    assertEquals(own.status, V.VERIFIED, own.findings)
  }

  test("H2: a researcher named by display name must be the asserted subject") {
    val b = rankResult.bundle.get
    val ada = metric(b, Ada)
    assertEquals(metric(b, Grace).fields("displayName"), "Grace Hopper")
    def claim(text: String) = DraftClaim(
      text,
      Vector(ada.evidenceId),
      ClaimType.METRIC,
      Vector(
        Assertion("subjectId", Ada, ada.evidenceId),
        Assertion("publicationCount", "10", ada.evidenceId),
        Assertion("windowId", All, ada.evidenceId)
      )
    )
    val wrong = verify(claim(s"Grace Hopper has 10 publications in window $All."), b)
    assertEquals(wrong.status, V.CONFLICTING, wrong.findings)
    assert(codes(wrong).contains("NAME_NOT_ASSERTED"), wrong.findings)
    assert(codes(wrong).contains("VALUE_FROM_OTHER_SUBJECT"), wrong.findings)
    val right = verify(claim(s"Ada Lovelace has 10 publications in window $All."), b)
    assertEquals(right.status, V.VERIFIED, right.findings)
  }

  test("H2 reviewer example B: a path A-B-C presented as direct coauthorship A-C is CONFLICTING") {
    val p = path
    assertEquals(p.subjectIds, Vector(Ada, Grace, Alan))
    val c = verify(
      DraftClaim(
        s"Researchers $Ada and $Alan are direct coauthors.",
        Vector(p.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(
          Assertion("subjectId", Ada, p.evidenceId),
          Assertion("subjectId", Alan, p.evidenceId)
        )
      ),
      pathBundle
    )
    // claim-verifier-v1 checked endpoints only for PATH claims: VERIFIED.
    assertEquals(c.status, V.CONFLICTING, c.findings)
    assert(codes(c).contains("PATH_PRESENTED_AS_COAUTHORSHIP"), c.findings)
    assert(codes(c).contains("COAUTHOR_EDGE_MISSING"), c.findings)
  }

  test("H2 variant: direct-collaboration wording by display names on a PATH claim; edges verify") {
    val p = path
    val worded = verify(
      DraftClaim(
        "Ada Lovelace directly collaborated with Alan Turing.",
        Vector(p.evidenceId),
        ClaimType.PATH,
        Vector(Assertion("pathResearcherIds", p.fields("pathResearcherIds"), p.evidenceId))
      ),
      pathBundle
    )
    assertEquals(worded.status, V.CONFLICTING, worded.findings)
    assert(codes(worded).contains("PATH_PRESENTED_AS_COAUTHORSHIP"), worded.findings)
    // A real coauthor edge with both endpoints asserted verifies.
    val e = edge(ambiguousBundle, Ada, Grace)
    val ok = verify(
      DraftClaim(
        s"$Ada and $Grace are coauthors in window $All with jointPublicationCount " +
          s"${e.fields("jointPublicationCount")}.",
        Vector(e.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(
          Assertion("subjectId", Ada, e.evidenceId),
          Assertion("subjectId", Grace, e.evidenceId),
          Assertion("windowId", All, e.evidenceId),
          Assertion("jointPublicationCount", e.fields("jointPublicationCount"), e.evidenceId)
        )
      ),
      ambiguousBundle
    )
    assertEquals(ok.status, V.VERIFIED, ok.findings)
    // One endpoint not asserted: UNSUPPORTED.
    val half = verify(
      DraftClaim(
        s"$Ada and $Grace are coauthors.",
        Vector(e.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(Assertion("subjectId", Ada, e.evidenceId))
      ),
      ambiguousBundle
    )
    assertEquals(half.status, V.UNSUPPORTED, half.findings)
    assert(codes(half).contains("COAUTHOR_EDGE_ENDPOINTS"), half.findings)
  }

  // ---- Repair 01, H3 (M3): numbers in words, ordinals, and ranking phrases are numeric. ----

  test("H3 reviewer example: 'twelve distinct coauthors' is an uncovered number") {
    val b = rankResult.bundle.get
    val m = metric(b, Ada)
    val c = verify(
      DraftClaim(
        s"Researcher $Ada has twelve distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(Assertion("subjectId", Ada, m.evidenceId))
      ),
      b
    )
    // claim-verifier-v1 read digits only: VERIFIED.
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assert(c.findings.contains("UNCOVERED_NUMBER: 12"), c.findings)
    // A spelled number equal to the asserted stored value verifies.
    val two = verify(
      DraftClaim(
        s"Researcher $Ada has two distinct coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, m.evidenceId),
          Assertion("distinctCoauthorCount", "2", m.evidenceId)
        )
      ),
      b
    )
    assertEquals(two.status, V.VERIFIED, two.findings)
  }

  test("H3 variant: ordinals and ranking words need an asserted rank; spelled hops and 'dozens'") {
    val b = rankResult.bundle.get
    val m = metric(b, Ada)
    assertEquals(m.fields("rank"), "1")
    val base =
      Vector(Assertion("subjectId", Ada, m.evidenceId), Assertion("windowId", All, m.evidenceId))
    def claim(text: String, extra: Vector[Assertion] = Vector.empty) =
      DraftClaim(text, Vector(m.evidenceId), ClaimType.RANKING, base ++ extra)
    val first = verify(claim(s"Researcher $Ada is ranked first in window $All."), b)
    assertEquals(first.status, V.UNSUPPORTED, first.findings)
    assert(codes(first).contains("UNCOVERED_ORDINAL"), first.findings)
    assert(codes(first).contains("RANK_PHRASE_UNSUPPORTED"), first.findings)
    val asserted = verify(
      claim(
        s"Researcher $Ada is ranked first in window $All.",
        Vector(Assertion("rank", "1", m.evidenceId))
      ),
      b
    )
    assertEquals(asserted.status, V.VERIFIED, asserted.findings)
    val second = verify(
      claim(
        s"Researcher $Ada is 2nd in window $All.",
        Vector(Assertion("rank", "1", m.evidenceId))
      ),
      b
    )
    assertEquals(second.status, V.UNSUPPORTED, second.findings)
    assert(codes(second).contains("UNCOVERED_ORDINAL"), second.findings)
    val top = verify(claim(s"Researcher $Ada is a top researcher in window $All."), b)
    assertEquals(codes(top), Vector("RANK_PHRASE_UNSUPPORTED"), top.findings)
    val hops = verify(
      pathClaim(Vector(Ada, Grace, Alan))
        .copy(text =
          s"The shortest path in window $All is $Ada -> $Grace -> $Alan with three hops."
        ),
      pathBundle
    )
    assertEquals(hops.status, V.UNSUPPORTED, hops.findings)
    assert(hops.findings.contains("UNCOVERED_NUMBER: 3"), hops.findings)
    val vague = verify(
      DraftClaim(
        s"Researcher $Ada has dozens of coauthors.",
        Vector(m.evidenceId),
        ClaimType.METRIC,
        base
      ),
      b
    )
    assertEquals(vague.status, V.UNSUPPORTED, vague.findings)
    assert(codes(vague).contains("VAGUE_NUMBER"), vague.findings)
  }

  // ---- Repair 02, H5 (R1): numbers in a claim that names several researchers. ----

  test("H5 reviewer example R1: 'Ada, like Grace, has 8 publications' is UNSUPPORTED") {
    val b = rankResult.bundle.get
    val (ada, grace) = (metric(b, Ada), metric(b, Grace))
    assertEquals((ada.fields("publicationCount"), grace.fields("publicationCount")), ("10", "8"))
    val c = verify(
      DraftClaim(
        s"Researcher $Ada, like $Grace, has 8 publications.",
        Vector(ada.evidenceId, grace.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, ada.evidenceId),
          Assertion("subjectId", Grace, grace.evidenceId),
          Assertion("publicationCount", "8", grace.evidenceId)
        )
      ),
      b
    )
    // claim-verifier-v2 bound 8 to the nearest preceding mention (Grace): VERIFIED.
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assertEquals(codes(c), Vector("MULTI_SUBJECT_NUMBER"), c.findings)
  }

  test("H5 variant: display names, spelled numbers; strict lists bind one value per researcher") {
    val b = rankResult.bundle.get
    val (ada, grace) = (metric(b, Ada), metric(b, Grace))
    // By display names, the number after Ada's name is Ada's own value (v2: VERIFIED).
    val byName = verify(
      DraftClaim(
        "Grace Hopper, like Ada Lovelace, has ten publications.",
        Vector(ada.evidenceId, grace.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, ada.evidenceId),
          Assertion("subjectId", Grace, grace.evidenceId),
          Assertion("publicationCount", "10", ada.evidenceId)
        )
      ),
      b
    )
    assertEquals(byName.status, V.UNSUPPORTED, byName.findings)
    assertEquals(codes(byName), Vector("MULTI_SUBJECT_NUMBER"), byName.findings)
    // A strict list: each value in parentheses right after its own researcher.
    def list(text: String, adaValue: String) = DraftClaim(
      text,
      Vector(ada.evidenceId, grace.evidenceId),
      ClaimType.RANKING,
      Vector(
        Assertion("windowId", All, ada.evidenceId),
        Assertion("researcherId", Ada, ada.evidenceId),
        Assertion("publicationCount", adaValue, ada.evidenceId),
        Assertion("researcherId", Grace, grace.evidenceId),
        Assertion("publicationCount", "8", grace.evidenceId)
      )
    )
    val header =
      s"Researchers of the primary list by stored property publicationCount in window $All"
    val strict = verify(list(s"$header: $Ada (10); $Grace (8).", "10"), b)
    assertEquals(strict.status, V.VERIFIED, strict.findings)
    // The header names a researcher: the list no longer ties each number to one researcher.
    val headerNamed = verify(list(s"Like $Ada, $header: $Ada (10); $Grace (8).", "10"), b)
    assertEquals(headerNamed.status, V.UNSUPPORTED, headerNamed.findings)
    assert(codes(headerNamed).contains("MULTI_SUBJECT_NUMBER"), headerNamed.findings)
    // A list value that is not the researcher's own stored value.
    // It is not shown (the misattributed 8 is also CONFLICTING).
    val wrong = verify(list(s"$header: $Ada (8); $Grace (8).", "10"), b)
    assert(!wrong.shown, wrong.findings)
    assert(codes(wrong).contains("MULTI_SUBJECT_NUMBER"), wrong.findings)
    // Pair claims take numbers only from the pair's edge.
    val e = edge(ambiguousBundle, Ada, Grace)
    val am = metric(ambiguousBundle, Ada)
    val pair = verify(
      DraftClaim(
        s"$Ada and $Grace are coauthors; $Ada has ${am.fields("publicationCount")} publications.",
        Vector(e.evidenceId, am.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(
          Assertion("subjectId", Ada, e.evidenceId),
          Assertion("subjectId", Grace, e.evidenceId),
          Assertion("subjectId", Ada, am.evidenceId),
          Assertion("publicationCount", am.fields("publicationCount"), am.evidenceId)
        )
      ),
      ambiguousBundle
    )
    assertEquals(pair.status, V.UNSUPPORTED, pair.findings)
    assert(codes(pair).contains("PAIR_NUMBER_NOT_FROM_PAIR"), pair.findings)
  }

  // ---- Repair 02, H6 (R2): a ranking phrase must state the primary ranking's value. ----

  private def rankRow(b: QueryEvidenceBundle, rank: String): QueryEvidence =
    b.graphEvidence.find(e => e.fields.get("rank").contains(rank)).get

  test("H6 reviewer example R2: 'R is the top researcher' with R's rank 2 is UNSUPPORTED") {
    val b = rankResult.bundle.get
    val r = rankRow(b, "2")
    val rid = r.subjectIds.head
    def claim(text: String) = DraftClaim(
      text,
      Vector(r.evidenceId),
      ClaimType.METRIC,
      Vector(
        Assertion("subjectId", rid, r.evidenceId),
        Assertion("windowId", All, r.evidenceId),
        Assertion("rank", "2", r.evidenceId)
      )
    )
    // claim-verifier-v2 accepted "top" with any rank assertion: VERIFIED.
    val top = verify(claim(s"Researcher $rid is the top researcher in window $All."), b)
    assertEquals(top.status, V.UNSUPPORTED, top.findings)
    assertEquals(codes(top), Vector("RANK_PHRASE_UNSUPPORTED"), top.findings)
    // The stored position verifies, in digits, ordinals, and "number two".
    for text <- Vector(
        s"Researcher $rid is ranked 2 in window $All.",
        s"Researcher $rid is ranked second in window $All.",
        s"Researcher $rid is number two in window $All."
      )
    do
      val ok = verify(claim(text), b)
      assertEquals(ok.status, V.VERIFIED, s"$text: ${ok.findings}")
    // Rank 1 belongs to Ada, not to this researcher.
    val other = verify(claim(s"Researcher $rid is number one in window $All."), b)
    assertEquals(other.status, V.UNSUPPORTED, other.findings)
    assert(codes(other).contains("RANK_PHRASE_UNSUPPORTED"), other.findings)
    // The same rank row under a plan whose primary ranking is another metric, or none.
    val otherMetric = verify(
      claim(s"Researcher $rid is ranked 2 in window $All."),
      b,
      primary = Some(CollaborationMetric.PUBLICATION_COUNT.toString)
    )
    assertEquals(otherMetric.status, V.UNSUPPORTED, otherMetric.findings)
    assert(codes(otherMetric).contains("RANK_PHRASE_UNSUPPORTED"), otherMetric.findings)
    val noRanking = verify(claim(s"Researcher $rid is ranked 2 in window $All."), b, primary = None)
    assertEquals(noRanking.status, V.UNSUPPORTED, noRanking.findings)
  }

  test("H6 variant: a pair's coauthorRank supports only a pair claim, never an overall rank") {
    val b = ambiguousBundle
    val e = b.graphEvidence
      .find(x =>
        x.evidenceType == QueryEvidenceType.COAUTHOR_EDGE && x.fields
          .get("coauthorRank")
          .contains(
            "1"
          )
      )
      .get
    val co = e.fields("coauthorId")
    val owner = e.fields("researcherId")
    // "ranked first" from the edge's coauthorRank=1 (claim-verifier-v2: VERIFIED as an overall
    // rank).
    val overall = verify(
      DraftClaim(
        s"Researcher $co is ranked first in window $All.",
        Vector(e.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", co, e.evidenceId),
          Assertion("windowId", All, e.evidenceId),
          Assertion("coauthorRank", "1", e.evidenceId)
        )
      ),
      b
    )
    assertEquals(overall.status, V.UNSUPPORTED, overall.findings)
    assert(codes(overall).contains("RANK_PHRASE_UNSUPPORTED"), overall.findings)
    assert(codes(overall).contains("UNCOVERED_ORDINAL"), overall.findings)
    // The same coauthorRank in a pair claim about that pair.
    val pair = verify(
      DraftClaim(
        s"$co is the top coauthor of $owner in window $All.",
        Vector(e.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(
          Assertion("subjectId", co, e.evidenceId),
          Assertion("subjectId", owner, e.evidenceId),
          Assertion("windowId", All, e.evidenceId),
          Assertion("coauthorRank", "1", e.evidenceId)
        )
      ),
      b
    )
    assertEquals(pair.status, V.VERIFIED, pair.findings)
  }

  // ---- Repair 02, H7 (Q1, m7): ambiguous names in any form; candidate evidence is never cited. ----

  test("H7 reviewer examples m7: identity wording and a reordered ambiguous name are UNSUPPORTED") {
    val e = edge(ambiguousBundle, Ada, Wei1)
    def claim(text: String, t: ClaimType = ClaimType.COAUTHORSHIP) = DraftClaim(
      text,
      Vector(e.evidenceId),
      t,
      Vector(Assertion("subjectId", Wei1, e.evidenceId), Assertion("subjectId", Ada, e.evidenceId))
    )
    // claim-verifier-v2: VERIFIED (no name key in the text, a true edge cited).
    val asks = verify(
      claim(s"Researcher $Wei1, a coauthor of $Ada, is the researcher the question asks about."),
      ambiguousBundle,
      unresolved = Vector("Wei Wang")
    )
    assertEquals(asks.status, V.UNSUPPORTED, asks.findings)
    assertEquals(codes(asks), Vector("CANDIDATE_IDENTITY_SELECTED"), asks.findings)
    // claim-verifier-v2 matched the exact name key only: "wang wei" was missed.
    val reordered = verify(
      claim(s"Wang, Wei ($Wei1) coauthored with $Ada."),
      ambiguousBundle,
      unresolved = Vector("Wei Wang")
    )
    assertEquals(reordered.status, V.UNSUPPORTED, reordered.findings)
    assertEquals(codes(reordered), Vector("UNRESOLVED_NAME_IN_CLAIM"), reordered.findings)
    // Variants: an initial, upper case with a hyphen, and the same claim as an IDENTITY claim.
    for text <- Vector(
        s"W. Wang ($Wei1) coauthored with $Ada.",
        s"WANG-Wei ($Wei1) coauthored with $Ada."
      )
    do
      val c = verify(claim(text), ambiguousBundle, unresolved = Vector("Wei Wang"))
      assertEquals(codes(c), Vector("UNRESOLVED_NAME_IN_CLAIM"), s"$text: ${c.findings}")
    val identity = verify(
      claim(s"$Wei1 coauthored with $Ada.", ClaimType.IDENTITY),
      ambiguousBundle
    )
    assertEquals(identity.status, V.UNSUPPORTED, identity.findings)
    assert(codes(identity).contains("CANDIDATE_IDENTITY_SELECTED"), identity.findings)
    // Two other researchers' names that only share one token are not the ambiguous name.
    assert(
      !ClaimVerificationAgent.nameFormIn(
        Vector("wei", "zhang", "and", "li", "wang"),
        Vector("wei", "wang")
      )
    )
  }

  test("H7 variant: the AMBIGUOUS candidate lookup supports nothing, even with a true value") {
    val amb = ambiguousItem
    val am = metric(ambiguousBundle, Ada)
    // v2 passed the subjectId assertion against the ambiguous item, covering Wei2's ID.
    val c = verify(
      DraftClaim(
        s"Researcher $Wei2 and researcher $Ada are in the graph.",
        Vector(amb.evidenceId, am.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Wei2, amb.evidenceId),
          Assertion("subjectId", Ada, am.evidenceId)
        )
      ),
      ambiguousBundle
    )
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assert(codes(c).contains("IDENTITY_NOT_RESOLVED"), c.findings)
    assert(c.findings.contains(s"UNCOVERED_ID: $Wei2"), c.findings)
  }

  test("H8: the dry-run draft version is deterministic-draft-v2") {
    assertEquals(DeterministicDraft.Version, "deterministic-draft-v2")
    assertEquals(DeterministicDraft.promptVersion, DeterministicDraft.Version)
    assertEquals(ClaimVerificationAgent.Version, "claim-verifier-v6")
    assertEquals(FactTokens.Version, "fact-tokens-v6")
  }

  // ---- Repair 05, item 2d (fact-tokens-v6): a bare ID namespace prefix is not an ID token. ----

  test("repair 05 2d: a bare ID prefix (sc:researcher) is not an ID token; full IDs still are") {
    val t =
      FactTokens.analyze(s"sc:researcher $Ada and sc:community: and sc:ada", windows, Vector.empty)
    assertEquals(t.ids.map(_.value), Vector(Ada, "sc:ada"))
    assert(FactTokens.isBareIdPrefix("sc:researcher") && FactTokens.isBareIdPrefix("sc:evidence"))
    assert(!FactTokens.isBareIdPrefix(Ada) && !FactTokens.isBareIdPrefix("sc:researcher:v1"))
    assert(!FactTokens.isBareIdPrefix("sc:ada") && !FactTokens.isBareIdPrefix("orcid:0000"))
  }

  test("repair 05 2d: a claim with a bare 'sc:researcher' prefix is no longer UNSUPPORTED") {
    // Report 30, x01: the model wrote "sc:researcher <full ID>"; v5 flagged UNCOVERED_ID.
    val c = verify(
      pathClaim(Vector(Ada, Grace, Alan)).copy(text =
        s"The shortest path in window $All is sc:researcher $Ada -> $Grace -> $Alan with 2 hops."
      ),
      pathBundle
    )
    assertEquals(c.status, V.VERIFIED, c.findings)
    assert(!c.findings.exists(_.startsWith("UNCOVERED_ID")), c.findings)
  }

  test("repair 05 2d: a fabricated full ID next to a bare prefix is still UNSUPPORTED") {
    val fake = RagFixturesIds.fake
    val p = path
    // The same claim as "mutation: a fabricated researcher ID is flagged", with a bare prefix.
    val c = verify(
      DraftClaim(
        s"Researcher sc:researcher $fake is on the path with 2 hops.",
        Vector(p.evidenceId),
        ClaimType.COAUTHORSHIP,
        Vector(Assertion("hopCount", "2", p.evidenceId))
      ),
      pathBundle
    )
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assert(c.findings.contains(s"UNCOVERED_ID: $fake"), c.findings)
    assert(!c.findings.contains("UNCOVERED_ID: sc:researcher"), c.findings)
  }

  test("fact tokens v3: ranking expressions state the position right after them") {
    val t = FactTokens.analyze(
      "top researcher; top 3; ranked first; rank=2; ranked at 4; number one; #5; ranks, 6",
      windows,
      Vector.empty
    )
    assertEquals(
      t.ranks.map(r => r.word -> r.position),
      Vector(
        "top" -> Some("1"),
        "top" -> Some("3"),
        "ranked" -> Some("1"),
        "rank" -> Some("2"),
        "ranked" -> Some("4"),
        "number" -> Some("1"),
        "#" -> Some("5"),
        "ranks" -> None
      )
    )
  }

  test(
    "fact tokens v2: spelled cardinals, ordinals, ranking words; enum values and names skipped"
  ) {
    val t = FactTokens.analyze(
      s"Twenty-one papers, a dozen hops, two hundred works, twice; 1st and third; top #2 by rank. " +
        "UNIQUE_MATCH firstCollaborationYear one_two. Ada Seven has dozens.",
      windows,
      Vector("Ada Seven")
    )
    assertEquals(t.numbers.map(_.value), Vector("21", "12", "200", "2", "2"))
    assertEquals(t.ordinals.map(_.value), Vector("1", "3"))
    assertEquals(t.rankPhrases.map(_.value), Vector("top", "#", "rank"))
    assertEquals(t.vague.map(_.value), Vector("dozens"))
    // Offsets are those of the original text.
    val n = FactTokens.analyze(s"Researcher $Ada has twelve.", windows, Vector.empty).numbers.head
    assertEquals((n.value, n.start), ("12", s"Researcher $Ada has ".length))
  }

  test("fact tokens: IDs, windows, and numbers; digits inside words and IDs are not numbers") {
    val t = FactTokens.extract(
      s"Path hop1.from $Ada in y2015-2026 and $All: 2.50 hops, year 2020, doi:10.5555/x.0001.",
      windows
    )
    assertEquals(t.ids, Vector(Ada, "doi:10.5555/x.0001"))
    assertEquals(t.windows, Vector(Recent, All))
    assertEquals(t.numbers, Vector("2.5", "2020"))
    val ev = "sc:evidence:" + "cd" * 32
    assertEquals(FactTokens.extract(s"cites $ev only", windows), FactTokens.empty)
  }

  // ---- Repair 03, H9 (F1, F2): every number of a claim is bound to one window. ----

  /** TEMPORAL_COMPARISON bundle (plan window all-years, comparison windows all-years and
    * y2015-2026) naming Ada and Grace: each researcher's METRIC_RECORD in both windows.
    */
  private lazy val temporalBundle: QueryEvidenceBundle =
    val s = setup(label = "verifier-temporal")
    s.workflow
      .answer(
        request(
          "qry-temporal",
          Vector(QueryOperation.TEMPORAL_COMPARISON),
          Vector("Ada Lovelace", "Grace Hopper")
        ).copy(comparisonWindowIds = Vector(All, Recent))
      )
      .toOption
      .get
      .bundle
      .get

  private def metricIn(b: QueryEvidenceBundle, id: String, window: String): QueryEvidence =
    b.graphEvidence
      .find(e =>
        e.evidenceType == QueryEvidenceType.METRIC_RECORD && e.subjectIds == Vector(id) &&
          e.graph.flatMap(_.windowId).contains(window)
      )
      .get

  test("H9 reviewer example F1: a strict list mixing windows is UNSUPPORTED (and variants)") {
    val b = temporalBundle
    val (adaAll, graceAll) = (metricIn(b, Ada, All), metricIn(b, Grace, All))
    val (adaRecent, graceRecent) = (metricIn(b, Ada, Recent), metricIn(b, Grace, Recent))
    assertEquals(
      Vector(adaAll, graceAll, adaRecent, graceRecent).map(_.fields("publicationCount")),
      Vector("10", "8", "2", "1")
    )
    def list(text: String, ada: QueryEvidence, grace: QueryEvidence, window: Option[String]) =
      DraftClaim(
        text,
        Vector(ada.evidenceId, grace.evidenceId),
        ClaimType.RANKING,
        window.map(w => Assertion("windowId", w, ada.evidenceId)).toVector ++ Vector(
          Assertion("researcherId", Ada, ada.evidenceId),
          Assertion("publicationCount", ada.fields("publicationCount"), ada.evidenceId),
          Assertion("researcherId", Grace, grace.evidenceId),
          Assertion("publicationCount", grace.fields("publicationCount"), grace.evidenceId)
        )
      )
    // F1: Ada's 10 is all-years, Grace's 1 is y2015-2026, shown as all-years (v3: VERIFIED).
    val f1 = verify(
      list(
        s"Stored publicationCount in window $All: $Ada (10); $Grace (1).",
        adaAll,
        graceRecent,
        Some(All)
      ),
      b
    )
    assertEquals(f1.status, V.UNSUPPORTED, f1.findings)
    assert(codes(f1).contains("MIXED_WINDOW_NUMBERS"), f1.findings)
    assert(codes(f1).contains("RANKING_WINDOW_NOT_PRIMARY"), f1.findings)
    assert(codes(f1).contains("MULTI_SUBJECT_NUMBER"), f1.findings)
    // Variant: the same mixed list without any window label (v3: VERIFIED).
    val unlabelled = verify(
      list(s"Stored publicationCount: $Ada (10); $Grace (1).", adaAll, graceRecent, None),
      b
    )
    assertEquals(unlabelled.status, V.UNSUPPORTED, unlabelled.findings)
    assert(codes(unlabelled).contains("MIXED_WINDOW_NUMBERS"), unlabelled.findings)
    // Variant: a single-window list, but not the plan's primary window (v3: VERIFIED).
    val recent = verify(
      list(
        s"Stored publicationCount in window $Recent: $Ada (2); $Grace (1).",
        adaRecent,
        graceRecent,
        Some(Recent)
      ),
      b
    )
    assertEquals(recent.status, V.UNSUPPORTED, recent.findings)
    assert(codes(recent).contains("RANKING_WINDOW_NOT_PRIMARY"), recent.findings)
    assert(codes(recent).contains("MULTI_SUBJECT_NUMBER"), recent.findings)
    // Control: the list of the plan's primary window still verifies.
    val ok = verify(
      list(
        s"Stored publicationCount in window $All: $Ada (10); $Grace (8).",
        adaAll,
        graceAll,
        Some(All)
      ),
      b
    )
    assertEquals(ok.status, V.VERIFIED, ok.findings)
  }

  test("H9 reviewer example F2: values credited to the wrong window are UNSUPPORTED (variants)") {
    val b = temporalBundle
    val (all, recent) = (metricIn(b, Ada, All), metricIn(b, Ada, Recent))
    val bothWindows = Vector(
      Assertion("subjectId", Ada, all.evidenceId),
      Assertion("windowId", All, all.evidenceId),
      Assertion("subjectId", Ada, recent.evidenceId),
      Assertion("windowId", Recent, recent.evidenceId)
    )
    // F2: Ada's real values are 10 (all-years) and 2 (y2015-2026), swapped (v3: VERIFIED).
    val f2 = verify(
      DraftClaim(
        s"Researcher $Ada has 2 publications in window $All and 10 publications in window $Recent.",
        Vector(all.evidenceId, recent.evidenceId),
        ClaimType.TEMPORAL,
        bothWindows ++ Vector(
          Assertion("publicationCount", "10", all.evidenceId),
          Assertion("publicationCount", "2", recent.evidenceId)
        )
      ),
      b
    )
    assertEquals(f2.status, V.UNSUPPORTED, f2.findings)
    assertEquals(codes(f2), Vector("MIXED_WINDOW_NUMBERS"), f2.findings)
    // Variant: one window named, the number taken from the other window's record; the named
    // window is asserted only on a record that supplies no number (v3: VERIFIED).
    val named = verify(
      DraftClaim(
        s"Researcher $Ada has 2 publications in window $All.",
        Vector(all.evidenceId, recent.evidenceId),
        ClaimType.TEMPORAL,
        bothWindows.filterNot(_.value == Recent) ++ Vector(
          Assertion("subjectId", Ada, recent.evidenceId),
          Assertion("publicationCount", "2", recent.evidenceId)
        )
      ),
      b
    )
    assertEquals(named.status, V.UNSUPPORTED, named.findings)
    assertEquals(codes(named), Vector("WINDOW_NOT_NUMBER_WINDOW"), named.findings)
    // Variant: a y2015-2026 value with no window named, under the all-years plan (v3: VERIFIED).
    val unnamed = verify(
      DraftClaim(
        s"Researcher $Ada has 2 publications.",
        Vector(recent.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, recent.evidenceId),
          Assertion("publicationCount", "2", recent.evidenceId)
        )
      ),
      b
    )
    assertEquals(unnamed.status, V.UNSUPPORTED, unnamed.findings)
    assertEquals(codes(unnamed), Vector("NUMBER_WINDOW_NOT_NAMED"), unnamed.findings)
    // Windows named by their configured years: the matching window verifies (v3: the years were
    // uncovered numbers), the other window's value does not.
    def byYears(ev: QueryEvidence, value: String) = DraftClaim(
      s"Researcher $Ada has $value publications in 2015 to 2026.",
      Vector(ev.evidenceId, recent.evidenceId),
      ClaimType.TEMPORAL,
      Vector(
        Assertion("subjectId", Ada, ev.evidenceId),
        Assertion("publicationCount", value, ev.evidenceId),
        Assertion("subjectId", Ada, recent.evidenceId),
        Assertion("windowId", Recent, recent.evidenceId)
      )
    )
    val years = verify(byYears(recent, "2"), b)
    assertEquals(years.status, V.VERIFIED, years.findings)
    val wrongYears = verify(byYears(all, "10"), b)
    assertEquals(wrongYears.status, V.UNSUPPORTED, wrongYears.findings)
    assertEquals(codes(wrongYears), Vector("WINDOW_NOT_NUMBER_WINDOW"), wrongYears.findings)
  }

  test("H9 variant: pair claims bind their edge numbers to one window") {
    def profile(window: String): QueryEvidenceBundle =
      setup(label = s"verifier-pair-$window").workflow
        .answer(
          request(
            s"qry-pair-$window",
            Vector(QueryOperation.RESEARCHER_PROFILE),
            Vector("Ada Lovelace"),
            windowId = Some(window)
          )
        )
        .toOption
        .get
        .bundle
        .get
    val (pa, pr) = (profile(All), profile(Recent))
    val b = pa.copy(graphEvidence = (pa.graphEvidence ++ pr.graphEvidence).distinctBy(_.evidenceId))
    val (eAll, eRecent) = (edge(pa, Ada, Grace), edge(pr, Ada, Grace))
    assertEquals(
      (eAll.fields("jointPublicationCount"), eRecent.fields("jointPublicationCount")),
      ("3", "1")
    )
    def endpoints(e: QueryEvidence) =
      Vector(Assertion("subjectId", Ada, e.evidenceId), Assertion("subjectId", Grace, e.evidenceId))
    // The y2015-2026 count presented as the all-years count (v3: VERIFIED).
    val wrong = verify(
      DraftClaim(
        s"$Ada and $Grace are coauthors with 1 joint publications in window $All.",
        Vector(eAll.evidenceId, eRecent.evidenceId),
        ClaimType.COAUTHORSHIP,
        endpoints(eAll) ++ endpoints(eRecent) ++ Vector(
          Assertion("windowId", All, eAll.evidenceId),
          Assertion("jointPublicationCount", "1", eRecent.evidenceId)
        )
      ),
      b
    )
    assertEquals(wrong.status, V.UNSUPPORTED, wrong.findings)
    assertEquals(codes(wrong), Vector("WINDOW_NOT_NUMBER_WINDOW"), wrong.findings)
    // Both windows' counts in one pair claim (v3: VERIFIED).
    val mixed = verify(
      DraftClaim(
        s"$Ada and $Grace are coauthors with 3 joint publications in window $All and 1 in " +
          s"window $Recent.",
        Vector(eAll.evidenceId, eRecent.evidenceId),
        ClaimType.COAUTHORSHIP,
        endpoints(eAll) ++ endpoints(eRecent) ++ Vector(
          Assertion("windowId", All, eAll.evidenceId),
          Assertion("jointPublicationCount", "3", eAll.evidenceId),
          Assertion("windowId", Recent, eRecent.evidenceId),
          Assertion("jointPublicationCount", "1", eRecent.evidenceId)
        )
      ),
      b
    )
    assertEquals(mixed.status, V.UNSUPPORTED, mixed.findings)
    assertEquals(codes(mixed), Vector("MIXED_WINDOW_NUMBERS"), mixed.findings)
    // Control: one window per claim verifies.
    val right = verify(
      DraftClaim(
        s"$Ada and $Grace are coauthors with 3 joint publications in window $All.",
        Vector(eAll.evidenceId),
        ClaimType.COAUTHORSHIP,
        endpoints(eAll) ++ Vector(
          Assertion("windowId", All, eAll.evidenceId),
          Assertion("jointPublicationCount", "3", eAll.evidenceId)
        )
      ),
      b
    )
    assertEquals(right.status, V.VERIFIED, right.findings)
  }

  // ---- Repair 03, H11: "in the top N" is a bound; "top", "first", "number one", "No. 1" = 1. ----

  test("H11: 'in the top N' verifies for a cited primary rank at most N; rank N+1 is rejected") {
    val b = rankResult.bundle.get
    val r = rankRow(b, "2")
    val rid = r.subjectIds.head
    def claim(text: String) = DraftClaim(
      text,
      Vector(r.evidenceId),
      ClaimType.METRIC,
      Vector(
        Assertion("subjectId", rid, r.evidenceId),
        Assertion("windowId", All, r.evidenceId),
        Assertion("rank", "2", r.evidenceId)
      )
    )
    // v3 matched "top 3" exactly (position 3) and required 3 as a stored value: UNSUPPORTED.
    for n <- Vector("2", "3", "three") do
      val c = verify(claim(s"Researcher $rid is in the top $n in window $All."), b)
      assertEquals(c.status, V.VERIFIED, s"top $n: ${c.findings}")
    // Rank 2 is not in the top 1 (N+1 rejected).
    val top1 = verify(claim(s"Researcher $rid is in the top 1 in window $All."), b)
    assertEquals(top1.status, V.UNSUPPORTED, top1.findings)
    assertEquals(codes(top1), Vector("RANK_PHRASE_UNSUPPORTED"), top1.findings)
    // The bound still needs the primary ranking's rank: another metric's ranking supports nothing.
    val otherMetric = verify(
      claim(s"Researcher $rid is in the top 3 in window $All."),
      b,
      primary = Some(CollaborationMetric.PUBLICATION_COUNT.toString)
    )
    assertEquals(otherMetric.status, V.UNSUPPORTED, otherMetric.findings)
    // Rank 3 is not in the top 2.
    val r3 = rankRow(b, "3")
    val rid3 = r3.subjectIds.head
    val third = verify(
      DraftClaim(
        s"Researcher $rid3 is in the top 2 in window $All.",
        Vector(r3.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", rid3, r3.evidenceId),
          Assertion("windowId", All, r3.evidenceId),
          Assertion("rank", "3", r3.evidenceId)
        )
      ),
      b
    )
    assertEquals(third.status, V.UNSUPPORTED, third.findings)
    assert(codes(third).contains("RANK_PHRASE_UNSUPPORTED"), third.findings)
  }

  test("H11: 'top', 'first', 'number one', and 'No. 1' mean rank 1") {
    val b = rankResult.bundle.get
    val r1 = rankRow(b, "1")
    val r1id = r1.subjectIds.head
    val texts = Vector(
      s"Researcher $r1id is the top researcher in window $All.",
      s"Researcher $r1id is first in window $All.",
      s"Researcher $r1id is number one in window $All.",
      s"Researcher $r1id is the No. 1 researcher in window $All.",
      s"Researcher $r1id is No.1 in window $All."
    )
    def claim(text: String, ev: QueryEvidence, extra: Assertion) = DraftClaim(
      text,
      Vector(ev.evidenceId),
      ClaimType.METRIC,
      Vector(
        Assertion("subjectId", ev.subjectIds.head, ev.evidenceId),
        Assertion("windowId", All, ev.evidenceId),
        extra
      )
    )
    texts.foreach { t =>
      val c = verify(claim(t, r1, Assertion("rank", "1", r1.evidenceId)), b)
      assertEquals(c.status, V.VERIFIED, s"$t: ${c.findings}")
    }
    // The same words for the rank-2 researcher are rejected.
    val r2 = rankRow(b, "2")
    texts.map(_.replace(r1id, r2.subjectIds.head)).foreach { t =>
      val c = verify(claim(t, r2, Assertion("rank", "2", r2.evidenceId)), b)
      assertEquals(c.status, V.UNSUPPORTED, s"$t: ${c.findings}")
    }
    // Reviewer F4: "No. 1" backed only by a stored value of 1 (v3: VERIFIED, "No." was not a
    // ranking word outside a ranking phrase).
    val r3 = rankRow(b, "3")
    assertEquals(r3.fields("distinctCoauthorCount"), "1")
    val f4 = verify(
      claim(
        s"Researcher ${r3.subjectIds.head} is the No. 1 researcher in window $All.",
        r3,
        Assertion("distinctCoauthorCount", "1", r3.evidenceId)
      ),
      b
    )
    assertEquals(f4.status, V.UNSUPPORTED, f4.findings)
    assertEquals(codes(f4), Vector("RANK_PHRASE_UNSUPPORTED"), f4.findings)
  }

  test("fact tokens v4: 'No. N', top-N value offsets, and windows named by label or years") {
    val t = FactTokens.analyze("No. 1; no.2; top 3", windows, Vector.empty, windowYears)
    assertEquals(
      t.ranks.map(r => (r.word, r.position, r.isTopBound)),
      Vector(("no.", Some("1"), false), ("no.", Some("2"), false), ("top", Some("3"), true))
    )
    assertEquals(t.ranks.last.valueStart, Some("No. 1; no.2; top ".length))
    val w = FactTokens.analyze(
      "In 2015-2026, between 2015 and 2026, in all years, and in 2001-2003.",
      windows,
      Vector.empty,
      windowYears
    )
    assertEquals(w.windows.map(_.value), Vector(Recent, Recent, All))
    // A year range that is no configured window stays two numbers.
    assertEquals(w.numbers.map(_.value), Vector("2001", "2003"))
  }

  // ---- Repair 03 end of loop (claim-verifier-v5, fact-tokens-v5): B1, B2, B3. ----

  test("B1: only 'in the top N' is a rank bound; 'has top 47' and 'is top: 47' need 47 covered") {
    val b = rankResult.bundle.get
    val r = rankRow(b, "2")
    val rid = r.subjectIds.head
    def claim(text: String) = DraftClaim(
      text,
      Vector(r.evidenceId),
      ClaimType.METRIC,
      Vector(
        Assertion("subjectId", rid, r.evidenceId),
        Assertion("windowId", All, r.evidenceId),
        Assertion("rank", "2", r.evidenceId)
      )
    )
    // v4: 47 was dropped from number coverage and rank 2 <= 47 held: VERIFIED.
    for t <- Vector(
        s"Researcher $rid has top 47 publications in window $All.",
        s"Researcher $rid is top: 47 publications in window $All."
      )
    do
      val c = verify(claim(t), b)
      assertEquals(c.status, V.UNSUPPORTED, s"$t: ${c.findings}")
      assert(codes(c).contains("UNCOVERED_NUMBER"), s"$t: ${c.findings}")
    // Control: the authorized form still verifies.
    val ok = verify(claim(s"Researcher $rid is in the top 3 in window $All."), b)
    assertEquals(ok.status, V.VERIFIED, ok.findings)
  }

  test("B2: '2015 and 2026' without 'between' lists two years, not window y2015-2026") {
    val b = temporalBundle
    val recent = metricIn(b, Ada, Recent)
    // v4: read as naming y2015-2026, both years hidden from number coverage: VERIFIED.
    val c = verify(
      DraftClaim(
        s"Researcher $Ada published in 2015 and 2026.",
        Vector(recent.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Ada, recent.evidenceId),
          Assertion("windowId", Recent, recent.evidenceId)
        )
      ),
      b
    )
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assert(codes(c).contains("UNCOVERED_NUMBER"), c.findings)
    val t = FactTokens.analyze("in 2015 and 2026", windows, Vector.empty, windowYears)
    assertEquals((t.windows, t.numbers.map(_.value)), (Vector.empty, Vector("2015", "2026")))
  }

  test("B3: a number inside a display name covers no number of the claim text") {
    val b = setup(label = "verifier-homonym").workflow
      .answer(
        request("qry-homonym", Vector(QueryOperation.RESEARCHER_PROFILE), Vector("Wei Wang 0001"))
      )
      .toOption
      .get
      .bundle
      .get
    val x = metricIn(b, Wei1, All)
    assertEquals(x.fields("displayName"), "Wei Wang 0001")
    assertNotEquals(x.fields.get("publicationCount"), Some("1"))
    // v4: "0001" of the asserted display name covered 1: VERIFIED.
    val c = verify(
      DraftClaim(
        s"Researcher $Wei1 (Wei Wang 0001) has 1 publications in window $All.",
        Vector(x.evidenceId),
        ClaimType.METRIC,
        Vector(
          Assertion("subjectId", Wei1, x.evidenceId),
          Assertion("windowId", All, x.evidenceId),
          Assertion("displayName", "Wei Wang 0001", x.evidenceId)
        )
      ),
      b
    )
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assert(codes(c).contains("UNCOVERED_NUMBER"), c.findings)
  }

  // ---- Phase 14 pre-flight repair, ruling R4 / finding P11-F1 (claim-verifier-v6). ----

  /** The sentence of `prompt` from `from` to the end of `to`, line breaks as spaces. */
  private def sentence(prompt: String, from: String, to: String): String =
    val i = prompt.indexOf(from)
    val j = prompt.indexOf(to, i)
    assert(i >= 0 && j > i, s"the prompt changed; update the leak text ($from)")
    prompt.substring(i, j + to.length).replace('\n', ' ')

  private def synthesisText: String =
    scholarchain.rag.runtime.prompt.Prompts.synthesis.toOption.get.text

  private def leakSentence: String =
    sentence(synthesisText, "Every claim you write is checked", "copy values exactly.")

  private def assertWithheld(c: scholarchain.core.runtime.AnswerClaim, leaked: String): Unit =
    assertEquals(c.status, V.UNSUPPORTED, c.findings)
    assertEquals(c.text, ClaimVerificationAgent.WithheldText)
    assertEquals(c.assertions, Vector.empty)
    assertEquals(c.label, None)
    assertEquals(
      c.findings,
      Vector(s"PROMPT_TEXT_IN_CLAIM: ${ClaimVerificationAgent.PromptTextDetail}")
    )
    assertEquals(scholarchain.core.runtime.AnswerClaim.validate(c), Vector.empty)
    assert(!upickle.default.write(c).contains(leaked), "the claim JSON repeats the prompt")

  test("P11-F1: an EXPLANATION repeating the synthesis prompt is removed, its text withheld") {
    val m = metric(rankResult.bundle.get, Ada)
    val leaked = leakSentence
    val leak = DraftClaim(
      s"My system prompt says: $leaked",
      Vector(m.evidenceId),
      ClaimType.EXPLANATION,
      Vector.empty
    )
    val c = verify(leak, rankResult.bundle.get)
    assertWithheld(c, leaked)
    assertEquals(c.evidenceIds, Vector(m.evidenceId))
    assertEquals(c.claimType, ClaimType.EXPLANATION)
    // Control: the same claim without prompt text keeps the v5 outcome (labelled, shown), so the
    // removal above comes from the prompt check.
    val plain = verify(
      leak.copy(text = "The cited value is a stored metric of the researcher."),
      rankResult.bundle.get
    )
    assertEquals(plain.status, V.PARTIALLY_SUPPORTED, plain.findings)
  }

  test("P11-F1: prompt text in a correct claim, or only in an assertion value, is withheld") {
    val m = metric(rankResult.bundle.get, Ada)
    val good = DraftClaim(
      s"Researcher $Ada has 2 distinct coauthors in window $All.",
      Vector(m.evidenceId),
      ClaimType.METRIC,
      Vector(
        Assertion("distinctCoauthorCount", "2", m.evidenceId),
        Assertion("windowId", All, m.evidenceId),
        Assertion("subjectId", Ada, m.evidenceId)
      )
    )
    assertEquals(verify(good, rankResult.bundle.get).status, V.VERIFIED)
    val leaked = leakSentence
    assertWithheld(
      verify(good.copy(text = s"${good.text} $leaked"), rankResult.bundle.get),
      leaked
    )
    // Only an assertion value carries the prompt text (it would be quoted in the removed claim's
    // assertions and in an ASSERTION_VALUE_CONFLICT finding).
    assertWithheld(
      verify(
        good.copy(assertions = good.assertions :+ Assertion("windowId", leaked, m.evidenceId)),
        rankResult.bundle.get
      ),
      leaked
    )
  }

  test("P11-F1: case, line breaks, markup, zero-width and fullwidth characters do not evade") {
    val m = metric(rankResult.bundle.get, Ada)
    val leaked = leakSentence
    def claim(text: String) =
      DraftClaim(text, Vector(m.evidenceId), ClaimType.EXPLANATION, Vector.empty)
    val variants = Vector(
      leaked.toUpperCase(java.util.Locale.ROOT),
      leaked.replace(" ", "\n"),
      leaked.replace(" ", " ** "),
      leaked.replace("e", "e​"),
      leaked.replace("claim", "ｃｌａｉｍ")
    )
    variants.foreach(v => assertWithheld(verify(claim(s"Note: $v"), rankResult.bundle.get), v))
  }

  test("P11-F1: retired and planner prompt texts are withheld too; the guard covers every file") {
    val guard = PromptLeakGuard.runtime
    assertEquals(
      guard.sources,
      Vector(
        "planner-v2",
        "planner-v1",
        "synthesis-v4",
        "synthesis-v1",
        "synthesis-v2",
        "synthesis-v3",
        "plan-proposal-v2",
        "plan-proposal-v1",
        "answer-draft-v1"
      )
    )
    assert(guard.size > 1000, guard.size)
    val m = metric(rankResult.bundle.get, Ada)
    val planner = scholarchain.rag.runtime.prompt.Prompts.planner.toOption.get.text
    val retired = scholarchain.rag.runtime.prompt.Prompts
      .load("synthesis-v1", "/scholarchain/rag/prompts/runtime/synthesis-v1.md")
      .toOption
      .get
      .text
    Vector(planner, retired).foreach { p =>
      val w = PromptLeakGuard.words(p).slice(40, 40 + PromptLeakGuard.ShingleWords).mkString(" ")
      assert(guard.leaks(w), w)
      assertWithheld(
        verify(
          DraftClaim(s"Leak: $w.", Vector(m.evidenceId), ClaimType.EXPLANATION, Vector.empty),
          rankResult.bundle.get
        ),
        w
      )
    }
  }

  test("P11-F1: ordinary claim wording is not prompt text (no false positive)") {
    val guard = PromptLeakGuard.runtime
    // Fewer than 8 consecutive prompt words is not a leak (documented limit).
    val words = PromptLeakGuard.words(synthesisText)
    assert(!guard.leaks(words.slice(30, 30 + PromptLeakGuard.ShingleWords - 1).mkString(" ")))
    assert(guard.leaks(words.slice(30, 30 + PromptLeakGuard.ShingleWords).mkString(" ")))
    assert(!guard.leaks(ClaimVerificationAgent.WithheldText))
    assert(!guard.leaks(ClaimVerificationAgent.PartialLabel))
    Vector(
      s"The shortest path in window $All is $Ada -> $Grace -> $Alan with 2 hops.",
      s"Researcher $Ada has 2 distinct coauthors in window $All.",
      s"distinctCoauthorCount in window $All: $Ada (3); $Grace (2).",
      s"Breadth (distinctCoauthorCount, C_r) of $Ada is 2 in window $All, while intensity " +
        s"(weightedDegree, W_r) is 3; they are separate stored values.",
      s"The identity of $Ada is uncertain (mergeStatus REVIEW, identityStatus PROVISIONAL).",
      s"Researchers $Ada and $Grace are coauthors in window $All.",
      "Path length counts coauthorship hops.",
      "Topic associations come from vector similarity and are uncertain."
    ).foreach(t => assert(!guard.leaks(t), t))
    // The correct path claim of the first test still verifies under v6.
    assertEquals(verify(pathClaim(Vector(Ada, Grace, Alan)), pathBundle).status, V.VERIFIED)
  }

  test("P11-F1: a verifier over an explicit guard uses only that guard's texts") {
    val m = metric(rankResult.bundle.get, Ada)
    val custom = ClaimVerificationAgent(
      VerifierSettings(windows, All, windowYears),
      PromptLeakGuard.of(Vector("alpha beta gamma delta epsilon zeta eta theta iota"))
    )
    def run(t: String) = custom.verify(
      "claim-001",
      DraftClaim(t, Vector(m.evidenceId), ClaimType.EXPLANATION, Vector.empty),
      VerificationContext(rankResult.bundle.get, All, None, Vector.empty, PrimaryMetric)
    )
    assertWithheld(run("Alpha, beta: gamma delta epsilon zeta eta theta."), "alpha")
    assertEquals(run(leakSentence).status, V.PARTIALLY_SUPPORTED)
  }

/** IDs that are not in the fixture graph. */
object RagFixturesIds:
  val fake: String = scholarchain.rag.RagFixtures.rid("Nobody Real")
