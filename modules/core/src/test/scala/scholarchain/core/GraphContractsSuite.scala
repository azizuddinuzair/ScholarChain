package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators
import scholarchain.core.wire.SchemaVersions

/** Phase 6 graph contracts: stable IDs of merged researchers, components, communities, paths, and
  * graph runs, and the validation rules of every graph record. Golden values come from
  * `python3 -I modules/core/src/test/resources/golden/ids.py` (an independent implementation).
  */
class GraphContractsSuite extends munit.FunSuite:

  private def rejects(es: Vector[ValidationError], field: String, reasonPart: String = ""): Unit =
    assert(
      es.exists {
        case InvalidField(f, r) => f == field && r.contains(reasonPart)
        case _                  => false
      },
      s"expected $field ($reasonPart): ${es.map(_.message)}"
    )

  private val Orcid2 = "0000-0002-1694-233X"

  // ---- stable IDs ---------------------------------------------------------------------------

  test("every graph ID formula matches its independently computed golden value") {
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", Vector("Example Author Two"), Nil, Nil, Nil),
      Right(R3)
    )
    assertEquals(CoauthorEdgeId.of(R3, R2, Window, GraphPolicy), Right(Edge23))
    assertEquals(ComponentId.of(Window, GraphPolicy, R1), Right(ComponentIdValue))
    assertEquals(CommunityId.of(Window, GraphPolicy, R1), Right(CommunityIdValue))
    assertEquals(CommunityId.of(Window, GraphPolicy, R3), Right(CommunityId3))
    assertEquals(PathEvidenceId.of(Window, GraphPolicy, R1, R3, 6), Right(PathEvidenceIdValue))
    assertEquals(GraphRunId.of(GraphInputRuns, ConfigHash, GraphPolicy), Right(GraphRunIdValue))
  }

  test("merged researcher ID: one validated external ID that no one else carries is the ID") {
    val names = Vector("Josiah Carberry 0001", "Josiah Carberry")
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", names, Vector(OrcidId), Vector(OpenAlexAuthor), Nil),
      Right(R1)
    )
    // ORCID URL and lower-case forms normalize to the same iD.
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", names, Vector(s"https://orcid.org/$OrcidId"), Nil, Nil),
      Right(R1)
    )
    // Without an ORCID, a single OpenAlex author ID is the ID.
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", names, Nil, Vector(OpenAlexAuthor, OpenAlexAuthor), Nil),
      Right(s"openalex:$OpenAlexAuthor")
    )
  }

  test("merged researcher ID: ambiguous or shared external IDs fall back to the DBLP-name anchor") {
    val names = Vector("Wei Wang 0002", "Wei Wang 0001")
    val anchored = ResearcherId.scholarChainIdentity("sc-id-v1", "dblp-person:Wei Wang 0001")
    // Two ORCID iDs: ambiguous, even with one OpenAlex ID.
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", names, Vector(OrcidId, Orcid2), Vector("A1"), Nil),
      anchored
    )
    // Two OpenAlex IDs and no ORCID: ambiguous.
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", names, Nil, Vector("A1", "A2"), Nil),
      anchored
    )
    // An ORCID iD another researcher also carries is never used, and never falls back to OpenAlex.
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", names, Vector(OrcidId), Vector("A1"), Vector(R1)),
      anchored
    )
    // No external ID at all.
    assertEquals(CanonicalResearcherId.of("sc-id-v1", names, Nil, Nil, Nil), anchored)
  }

  test("merged researcher ID: input order does not matter; the smallest DBLP name anchors it") {
    val a = Vector("B Name", "A Name 0003", "C Name")
    val ids = a.permutations.map(p => CanonicalResearcherId.of("sc-id-v1", p, Nil, Nil, Nil))
    assertEquals(ids.toSet.size, 1)
    assertEquals(CanonicalResearcherId.anchor(a), Right("dblp-person:A Name 0003"))
    // The identity version is part of the ID.
    assertNotEquals(
      CanonicalResearcherId.of("sc-id-v2", a, Nil, Nil, Nil),
      CanonicalResearcherId.of("sc-id-v1", a, Nil, Nil, Nil)
    )
  }

  test("merged researcher ID: blank or missing names and malformed external IDs are rejected") {
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", Vector.empty, Nil, Nil, Nil),
      Left(InvalidField("dblpPersonNames", "must not be empty"))
    )
    assertEquals(
      CanonicalResearcherId.of("sc-id-v1", Vector("A", " "), Nil, Nil, Nil),
      Left(BlankField("dblpPersonNames"))
    )
    assert(
      CanonicalResearcherId
        .of("sc-id-v1", Vector("A"), Vector("0000-0002-1825-0098"), Nil, Nil)
        .isLeft
    )
    assert(CanonicalResearcherId.of("sc-id-v1", Vector("A"), Nil, Vector("W123"), Nil).isLeft)
    assert(CanonicalResearcherId.of("Bad Version", Vector("A"), Nil, Nil, Nil).isLeft)
  }

  test("DBLP person names: the base identity is the raw name; homonym numbers are parsed") {
    assertEquals(DblpPersonName.baseIdentity("Wei Wang 0001"), Right("Wei Wang 0001"))
    assertEquals(DblpPersonName.baseIdentity("  "), Left(BlankField("dblpPersonName")))
    assertEquals(DblpPersonName.homonymNumber("Wei Wang 0001"), Some("0001"))
    assertEquals(DblpPersonName.homonymNumber("Luís Gomes  0002"), Some("0002"))
    assertEquals(DblpPersonName.homonymNumber("Wei Wang"), None)
    assertEquals(DblpPersonName.homonymNumber("Wei Wang 001"), None)
    assertEquals(DblpPersonName.homonymNumber("Wei Wang 00011"), None)
    assertEquals(DblpPersonName.homonymNumber("0001"), None)
    assertEquals(DblpPersonName.withoutHomonymNumber("Wei Wang 0002"), "Wei Wang")
    assertEquals(DblpPersonName.withoutHomonymNumber("Wei Wang"), "Wei Wang")
  }

  test("component, community, and path IDs depend on window and policy; paths on direction") {
    val other = TimeWindow(2016, 2020)
    assertNotEquals(ComponentId.of(other, GraphPolicy, R1), Right(ComponentIdValue))
    assertNotEquals(ComponentId.of(Window, "graph-v2", R1), Right(ComponentIdValue))
    assertNotEquals(CommunityId.of(Window, "graph-v2", R1), Right(CommunityIdValue))
    // Component and community IDs of the same representative differ (separate tags).
    assertNotEquals(
      ComponentId.of(Window, GraphPolicy, R1).map(_.stripPrefix("sc:component:")),
      CommunityId.of(Window, GraphPolicy, R1).map(_.stripPrefix("sc:community:"))
    )
    assertNotEquals(PathEvidenceId.of(Window, GraphPolicy, R3, R1, 6), Right(PathEvidenceIdValue))
    assertNotEquals(PathEvidenceId.of(Window, GraphPolicy, R1, R3, 5), Right(PathEvidenceIdValue))
    assertEquals(
      PathEvidenceId.of(Window, GraphPolicy, R1, R1, 6),
      Left(SelfPair("sourceResearcherId/targetResearcherId", R1))
    )
    assert(PathEvidenceId.of(Window, GraphPolicy, R1, R3, 0).isLeft)
    val reversed = TimeWindow(2025, 2021)
    assertEquals(
      ComponentId.of(reversed, GraphPolicy, R1),
      Left(InvalidTimeWindow("window", 2025, 2021))
    )
    assertEquals(
      CommunityId.of(reversed, GraphPolicy, R1),
      Left(InvalidTimeWindow("window", 2025, 2021))
    )
    assertEquals(ComponentId.of(Window, " ", R1), Left(BlankField("policyVersion")))
    assertEquals(ComponentId.of(Window, GraphPolicy, ""), Left(BlankField("smallestResearcherId")))
  }

  test("graph run ID: input runs, config hash, and policy only; map order is irrelevant") {
    val reordered = Map("entityResolution" -> RunIdAttempt2, "hadoop" -> RunIdValue)
    assertEquals(GraphRunId.of(reordered, ConfigHash, GraphPolicy), Right(GraphRunIdValue))
    assertNotEquals(
      GraphRunId.of(GraphInputRuns.updated("hadoop", RunIdAttempt2), ConfigHash, GraphPolicy),
      Right(GraphRunIdValue)
    )
    assertNotEquals(GraphRunId.of(GraphInputRuns, ConfigHash, "graph-v2"), Right(GraphRunIdValue))
    assertNotEquals(
      GraphRunId.of(GraphInputRuns, "sha256:" + "0" * 64, GraphPolicy),
      Right(GraphRunIdValue)
    )
    // Swapping roles changes the ID: the role is part of the hash.
    assertNotEquals(
      GraphRunId.of(
        Map("hadoop" -> RunIdAttempt2, "entityResolution" -> RunIdValue),
        ConfigHash,
        GraphPolicy
      ),
      Right(GraphRunIdValue)
    )
    assert(GraphRunIdValue.startsWith("sc:run:") && IdFormats.RunIdForm.matches(GraphRunIdValue))
    assert(GraphRunId.of(Map.empty, ConfigHash, GraphPolicy).isLeft)
    assert(GraphRunId.of(Map("hadoop" -> "run-1"), ConfigHash, GraphPolicy).isLeft)
    assert(GraphRunId.of(GraphInputRuns, "abc", GraphPolicy).isLeft)
    assert(GraphRunId.of(GraphInputRuns, ConfigHash, "Graph V1").isLeft)
  }

  // ---- validation: every sample, and windows -------------------------------------------------

  test("every graph sample record is valid") {
    assertEquals(Validators.canonicalResearcher(canonicalResearcher), Vector.empty)
    assertEquals(Validators.canonicalResearcher(unmergedResearcher), Vector.empty)
    assertEquals(Validators.mentionResolution(mentionResolution), Vector.empty)
    assertEquals(Validators.coauthorEdge(coauthorEdge), Vector.empty)
    assertEquals(Validators.coauthorEdgeSupport(edgeSupport), Vector.empty)
    assertEquals(Validators.researcherMetrics(metrics), Vector.empty)
    assertEquals(Validators.componentSummary(componentSummary), Vector.empty)
    assertEquals(Validators.community(community), Vector.empty)
    assertEquals(Validators.communityLink(communityLink), Vector.empty)
    assertEquals(Validators.pathEvidence(pathEvidence), Vector.empty)
    assertEquals(Validators.pathEvidence(pathNotConnected), Vector.empty)
    assertEquals(Validators.distanceEstimate(distanceEstimate), Vector.empty)
    assertEquals(Validators.temporalTrend(temporalTrend), Vector.empty)
    assertEquals(Validators.researcherTemporalDelta(temporalDelta), Vector.empty)
    assertEquals(Validators.researcherFact(researcherFact), Vector.empty)
    assertEquals(Validators.communityFact(communityFact), Vector.empty)
    assertEquals(Validators.pathFact(pathFact), Vector.empty)
    assertEquals(Validators.workFact(workFact), Vector.empty)
    assertEquals(Validators.graphRunManifest(graphRunManifest), Vector.empty)
    assertEquals(Validators.loadManifest(loadManifest), Vector.empty)
  }

  test("every windowed graph record rejects start year after end year and a bad window ID") {
    val reversed = TimeWindow(2025, 2021)
    val bad = InvalidTimeWindow("window", 2025, 2021)
    val results = Vector(
      Validators.coauthorEdge(coauthorEdge.copy(window = reversed)),
      Validators.coauthorEdgeSupport(edgeSupport.copy(window = reversed)),
      Validators.researcherMetrics(metrics.copy(window = reversed)),
      Validators.componentSummary(componentSummary.copy(window = reversed)),
      Validators.community(community.copy(window = reversed)),
      Validators.communityLink(communityLink.copy(window = reversed)),
      Validators.pathEvidence(pathEvidence.copy(window = reversed)),
      Validators.distanceEstimate(distanceEstimate.copy(window = reversed)),
      Validators.temporalTrend(temporalTrend.copy(window = reversed)),
      Validators.researcherFact(researcherFact.copy(window = reversed)),
      Validators.communityFact(communityFact.copy(window = reversed)),
      Validators.pathFact(pathFact.copy(window = reversed)),
      Validators.workFact(workFact.copy(window = reversed))
    )
    results.zipWithIndex.foreach((es, i) => assert(es.contains(bad), s"record $i: $es"))
    val badIds = Vector(
      Validators.coauthorEdge(coauthorEdge.copy(windowId = "All Years")),
      Validators.componentSummary(componentSummary.copy(windowId = "")),
      Validators.temporalTrend(temporalTrend.copy(windowId = "y2021_2025"))
    )
    badIds.foreach(es =>
      assert(es.exists { case MalformedStableId("windowId", _, _) => true; case _ => false }, es)
    )
    assert(
      Validators
        .researcherTemporalDelta(temporalDelta.copy(toWindow = TimeWindow(2026, 2015)))
        .contains(InvalidTimeWindow("toWindow", 2026, 2015))
    )
  }

  // ---- canonical researcher and mention resolution ------------------------------------------

  test("researcher merge status: MERGED needs several names; REJECTED_* keep one name") {
    val v = Validators.canonicalResearcher
    rejects(v(canonicalResearcher.copy(mergeClusterSize = 3)), "mergeClusterSize", "MERGED")
    rejects(
      v(unmergedResearcher.copy(mergeStatus = MergeStatus.MERGED, mergeClusterSize = 1)),
      "dblpPersonNames",
      "at least two names"
    )
    rejects(v(unmergedResearcher.copy(mergeClusterSize = 2)), "mergeClusterSize", "UNMERGED")
    rejects(
      v(canonicalResearcher.copy(mergeStatus = MergeStatus.UNMERGED, mergeClusterSize = 1)),
      "dblpPersonNames",
      "exactly one name"
    )
    // A rejected cluster leaves each name as its own researcher, from a cluster of >= 2 names.
    val oversize =
      unmergedResearcher.copy(mergeStatus = MergeStatus.REJECTED_OVERSIZE, mergeClusterSize = 26)
    assertEquals(v(oversize), Vector.empty)
    val conflict = unmergedResearcher.copy(
      mergeStatus = MergeStatus.REJECTED_CONFLICT,
      mergeClusterSize = 3,
      conflictDecisionCount = 1,
      identityStatus = MatchOutcome.CONFLICT
    )
    assertEquals(v(conflict), Vector.empty)
    rejects(v(oversize.copy(mergeClusterSize = 1)), "mergeClusterSize", ">= 2")
    // Phase 6 repair 01, rulings H2 (REJECTED_ID_CONFLICT) and H1 (REJECTED_HOMONYM): validated
    // exactly like the other rejected statuses: one name, from a cluster of >= 2 names.
    val idConflict = unmergedResearcher.copy(
      mergeStatus = MergeStatus.REJECTED_ID_CONFLICT,
      mergeClusterSize = 2,
      acceptedDecisionCount = 1
    )
    val homonym = unmergedResearcher.copy(
      mergeStatus = MergeStatus.REJECTED_HOMONYM,
      dblpPersonNames = Vector("Example Author Two"),
      mergeClusterSize = 4,
      acceptedDecisionCount = 3
    )
    assertEquals(v(idConflict), Vector.empty)
    assertEquals(v(homonym), Vector.empty)
    rejects(v(idConflict.copy(mergeClusterSize = 1)), "mergeClusterSize", ">= 2")
    rejects(v(homonym.copy(mergeClusterSize = 1)), "mergeClusterSize", ">= 2")
    rejects(
      v(idConflict.copy(dblpPersonNames = Vector("A", "B"), mergeClusterSize = 2)),
      "dblpPersonNames",
      "one name"
    )
    rejects(
      v(homonym.copy(dblpPersonNames = Vector("Bin Li 0006", "Bin Li 0017"))),
      "dblpPersonNames",
      "one name"
    )
    rejects(
      v(conflict.copy(dblpPersonNames = Vector("A", "B"))),
      "dblpPersonNames",
      "one name"
    )
    rejects(
      v(
        canonicalResearcher.copy(dblpPersonNames =
          Vector("Josiah Carberry 0001", "Josiah Carberry")
        )
      ),
      "dblpPersonNames",
      "sorted"
    )
  }

  test("researcher identity status follows the decision counts; REJECTED is never a status") {
    val v = Validators.canonicalResearcher
    rejects(
      v(canonicalResearcher.copy(identityStatus = MatchOutcome.ACCEPTED)),
      "identityStatus",
      "UNRESOLVED"
    )
    rejects(v(canonicalResearcher.copy(conflictDecisionCount = 1)), "identityStatus", "CONFLICT")
    rejects(
      v(unmergedResearcher.copy(identityStatus = MatchOutcome.REJECTED)),
      "identityStatus",
      "ACCEPTED"
    )
    rejects(
      v(unmergedResearcher.copy(unresolvedDecisionCount = -1)),
      "unresolvedDecisionCount",
      ">= 0"
    )
    rejects(
      v(canonicalResearcher.copy(internalRejectedPairCount = 3)),
      "internalRejectedPairCount",
      "rejectedDecisionCount"
    )
  }

  test(
    "researcher ID rule: external-ID IDs need that single ID; sc IDs need the DBLP-name anchor"
  ) {
    val v = Validators.canonicalResearcher
    // An orcid: ID whose ORCID is not among the external IDs.
    rejects(
      v(
        canonicalResearcher.copy(
          externalIds = Vector(ExternalId(ExternalIdTypes.OpenAlex, "A5023888391")),
          orcid = None
        )
      ),
      "researcherId",
      "orcid:"
    )
    // Two ORCIDs: the researcher cannot carry an orcid: ID, and the orcid field must be None.
    val twoOrcids = Vector(
      ExternalId(ExternalIdTypes.Orcid, Orcid2),
      ExternalId(ExternalIdTypes.Orcid, OrcidId)
    )
    val ambiguous = v(canonicalResearcher.copy(externalIds = twoOrcids, openAlexAuthorId = None))
    rejects(ambiguous, "researcherId", "orcid:")
    rejects(ambiguous, "orcid", "single ORCID")
    // An sc: ID that is not anchored on the smallest DBLP person name.
    val renamed = unmergedResearcher.copy(dblpPersonNames = Vector("Example Author Three"))
    val expected = ResearcherId.scholarChainIdentity("sc-id-v1", "dblp-person:Example Author Three")
    assertEquals(
      v(renamed),
      Vector(StableIdMismatch("researcherId", R3, expected.toOption.get))
    )
    // The old R2 anchor form is not a canonical researcher ID any more.
    assert(v(unmergedResearcher.copy(researcherId = R2)).exists {
      case StableIdMismatch("researcherId", R2, _) => true
      case _                                       => false
    })
    // External ID types and values are validated, in canonical order.
    rejects(
      v(unmergedResearcher.copy(externalIds = Vector(ExternalId("Scopus Author ID", "1")))),
      "externalIds[0].idType",
      "not a researcher external ID type"
    )
    assert(
      v(
        unmergedResearcher.copy(externalIds =
          Vector(ExternalId(ExternalIdTypes.Orcid, "0000-0002-1825-0098"))
        )
      )
        .exists { case MalformedStableId("externalIds[0].value", _, _) => true; case _ => false }
    )
    rejects(
      v(canonicalResearcher.copy(externalIds = canonicalResearcher.externalIds.reverse)),
      "externalIds",
      "canonical order"
    )
  }

  test("mention resolution: LLM-adjudicated paths never merge; path, status, and counts agree") {
    val v = Validators.mentionResolution
    rejects(
      v(
        mentionResolution.copy(acceptedMatchPaths =
          Vector(MatchPath.EXACT_ID, MatchPath.LLM_ADJUDICATED)
        )
      ),
      "acceptedMatchPaths",
      "LLM_ADJUDICATED"
    )
    rejects(
      v(
        mentionResolution.copy(acceptedMatchPaths =
          Vector(MatchPath.PROBABILISTIC, MatchPath.EXACT_ID)
        )
      ),
      "acceptedMatchPaths",
      "declaration order"
    )
    rejects(
      v(mentionResolution.copy(resolutionPath = ResolutionPath.DBLP_PERSON_NAME)),
      "resolutionPath",
      "MERGED"
    )
    rejects(
      v(mentionResolution.copy(mergeStatus = MergeStatus.REJECTED_CONFLICT)),
      "resolutionPath",
      "MERGED"
    )
    rejects(
      v(mentionResolution.copy(unresolvedDecisionCount = 1)),
      "resolutionStatus",
      "UNRESOLVED"
    )
    rejects(
      v(mentionResolution.copy(acceptedDecisionCount = 0)),
      "acceptedMatchPaths",
      "empty when no ACCEPTED"
    )
    rejects(
      v(mentionResolution.copy(acceptedMatchPaths = Vector.empty)),
      "acceptedMatchPaths",
      "must list"
    )
    assert(
      v(mentionResolution.copy(confidence = 1.5)).contains(ConfidenceOutOfRange("confidence", 1.5))
    )
    // An unmerged mention with a CONFLICT decision touching it.
    val conflicted = mentionResolution.copy(
      resolutionPath = ResolutionPath.DBLP_PERSON_NAME,
      mergeStatus = MergeStatus.REJECTED_CONFLICT,
      resolutionStatus = MatchOutcome.CONFLICT,
      conflictDecisionCount = 1
    )
    assertEquals(v(conflicted), Vector.empty)
    // Phase 6 repair 01 (H1, H2): a mention of a rejected cluster resolves by its DBLP name alone.
    Vector(MergeStatus.REJECTED_ID_CONFLICT, MergeStatus.REJECTED_HOMONYM).foreach { s =>
      val rejected =
        mentionResolution.copy(resolutionPath = ResolutionPath.DBLP_PERSON_NAME, mergeStatus = s)
      assertEquals(v(rejected), Vector.empty, s.toString)
      rejects(
        v(rejected.copy(resolutionPath = ResolutionPath.ACCEPTED_LINK_MERGE)),
        "resolutionPath",
        "MERGED"
      )
    }
  }

  // ---- edges, components, communities ------------------------------------------------------

  test("coauthor edge v3: the support pointer equals the joint work count") {
    rejects(
      Validators.coauthorEdge(coauthorEdge.copy(supportRowCount = 1)),
      "supportRowCount",
      "jointPublicationCount"
    )
    rejects(
      Validators.coauthorEdge(coauthorEdge.copy(representativeWorkIds = Vector(WorkDoi, WorkDoi))),
      "representativeWorkIds",
      "duplicates"
    )
  }

  test("coauthor edge support: canonical pair, recomputed edge ID, year inside the window") {
    val v = Validators.coauthorEdgeSupport
    rejects(v(edgeSupport.copy(year = 2020)), "year", "inside window 2021-2025")
    assert(
      v(edgeSupport.copy(researcherA = R2, researcherB = R1))
        .contains(NonCanonicalPairOrder("researcherA/researcherB", R2, R1))
    )
    assert(v(edgeSupport.copy(researcherB = R1)).contains(SelfPair("researcherA/researcherB", R1)))
    // A support row of the same pair in another window has another edge ID.
    val other = TimeWindow(2016, 2025)
    assert(
      v(edgeSupport.copy(window = other)).exists {
        case StableIdMismatch("edgeId", EdgeId, _) => true
        case _                                     => false
      }
    )
  }

  test("component summary: counts, fraction, and histogram agree") {
    val v = Validators.componentSummary
    rejects(v(componentSummary.copy(largestComponentFraction = 0.5)), "largestComponentFraction")
    rejects(v(componentSummary.copy(singletonCount = 3)), "singletonCount")
    rejects(v(componentSummary.copy(componentCount = 5)), "componentCount")
    rejects(
      v(
        componentSummary.copy(sizeHistogram =
          componentSummary.sizeHistogram.updated(2, SizeBucket(6, None, 1))
        )
      ),
      "sizeHistogram",
      "sum to componentCount"
    )
    rejects(
      v(
        componentSummary.copy(sizeHistogram =
          Vector(SizeBucket(1, Some(3), 1), SizeBucket(3, None, 1))
        )
      ),
      "sizeHistogram",
      "non-overlapping"
    )
    rejects(v(componentSummary.copy(largestComponentId = None)), "largestComponentId")
    val empty = componentSummary.copy(
      researcherCount = 0,
      componentCount = 0,
      largestComponentId = None,
      largestComponentSize = 0,
      largestComponentFraction = 0.0,
      singletonCount = 0,
      sizeHistogram = Vector.empty
    )
    assertEquals(v(empty), Vector.empty)
  }

  test("community: recomputed ID, internal edge bound, and canonical community links") {
    assertEquals(
      Validators.community(community.copy(labelResearcherId = R2)),
      Vector(
        StableIdMismatch(
          "communityId",
          CommunityIdValue,
          CommunityId.of(Window, GraphPolicy, R2).toOption.get
        )
      )
    )
    rejects(Validators.community(community.copy(internalEdgeCount = 2)), "internalEdgeCount")
    rejects(
      Validators.community(community.copy(internalJointPublicationCount = 0)),
      "internalJointPublicationCount"
    )
    assert(
      Validators
        .communityLink(communityLink.copy(communityA = CommunityIdValue, communityB = CommunityId3))
        .contains(NonCanonicalPairOrder("communityA/communityB", CommunityIdValue, CommunityId3))
    )
    rejects(
      Validators.communityLink(communityLink.copy(jointPublicationCount = 0)),
      "jointPublicationCount"
    )
  }

  // ---- paths and distances -------------------------------------------------------------------

  test("path evidence: hops chain from source to target with recomputed edge IDs") {
    val v = Validators.pathEvidence
    rejects(v(pathEvidence.copy(maxDepth = 1)), "hopCount", "[1, maxDepth]")
    rejects(v(pathEvidence.copy(hops = pathEvidence.hops.take(1))), "hops", "hopCount entries")
    val wrongEdge = pathEvidence.hops.updated(1, pathEvidence.hops(1).copy(edgeId = EdgeId))
    assert(v(pathEvidence.copy(hops = wrongEdge)).exists {
      case StableIdMismatch("hops[1].edgeId", EdgeId, Edge23) => true
      case _                                                  => false
    })
    val swapped = pathEvidence.hops.reverse
    rejects(v(pathEvidence.copy(hops = swapped)), "hops[0]", "researcherIds(i)")
    rejects(
      v(pathEvidence.copy(researcherIds = Vector(R1, R1, R3))),
      "researcherIds",
      "repeat"
    )
    rejects(v(pathEvidence.copy(selections = Vector.empty)), "selections")
    rejects(
      v(pathEvidence.copy(selections = Vector(PathSelection.EXPLICIT, PathSelection.TOP_K))),
      "selections"
    )
    // The ID is recomputed from window, policy, source, target, and maxDepth.
    assert(v(pathEvidence.copy(maxDepth = 7)).exists {
      case StableIdMismatch("pathEvidenceId", PathEvidenceIdValue, _) => true
      case _                                                          => false
    })
  }

  test("path evidence: 'not connected within maxDepth' is explicit and carries no path") {
    val v = Validators.pathEvidence
    rejects(v(pathNotConnected.copy(hopCount = Some(1))), "hopCount", "None when not connected")
    rejects(v(pathNotConnected.copy(researcherIds = Vector(R1, R3))), "researcherIds")
    rejects(v(pathNotConnected.copy(hops = pathEvidence.hops.take(1))), "hops")
    rejects(v(pathEvidence.copy(hopCount = None)), "hopCount", "required when CONNECTED")
  }

  test("distance estimate: mean, 90th percentile, truncation, and pair bounds are consistent") {
    val v = Validators.distanceEstimate
    rejects(
      v(distanceEstimate.copy(estimatedAveragePathLength = Some(1.5))),
      "estimatedAveragePathLength"
    )
    rejects(v(distanceEstimate.copy(effectiveDiameter90 = Some(1))), "effectiveDiameter90")
    rejects(v(distanceEstimate.copy(unreachedWithinCap = 1)), "truncated")
    rejects(v(distanceEstimate.copy(truncated = true)), "truncated")
    rejects(
      v(
        distanceEstimate.copy(distanceHistogram = Vector(DistanceCount(2, 1), DistanceCount(1, 3)))
      ),
      "distanceHistogram",
      "ascending"
    )
    rejects(
      v(
        distanceEstimate.copy(distanceHistogram = Vector(DistanceCount(1, 3), DistanceCount(13, 1)))
      ),
      "distanceHistogram[1].distance",
      "depthCap"
    )
    rejects(v(distanceEstimate.copy(sourcesUsed = 3)), "sourcesUsed")
    rejects(
      v(
        distanceEstimate.copy(distanceHistogram = Vector(DistanceCount(1, 4), DistanceCount(2, 1)))
      ),
      "distanceHistogram",
      "sourcesUsed * (componentSize - 1)"
    )
    // Truncated at the cap: one pair unreached; statistics cover reached pairs only.
    val truncated = distanceEstimate.copy(
      distanceHistogram = Vector(DistanceCount(1, 3)),
      unreachedWithinCap = 1,
      estimatedAveragePathLength = Some(1.0),
      effectiveDiameter90 = Some(1),
      truncated = true
    )
    assertEquals(v(truncated), Vector.empty)
    val nothing = truncated.copy(
      distanceHistogram = Vector.empty,
      estimatedAveragePathLength = None,
      effectiveDiameter90 = None
    )
    assertEquals(v(nothing), Vector.empty)
  }

  // ---- temporal and facts -------------------------------------------------------------------

  test("temporal rows: bounds, and deltas between consecutive non-overlapping windows") {
    rejects(Validators.temporalTrend(temporalTrend.copy(meanTeamSize = 4.0)), "meanTeamSize")
    rejects(
      Validators.temporalTrend(temporalTrend.copy(largestComponentFraction = 1.5)),
      "largestComponentFraction"
    )
    rejects(Validators.temporalTrend(temporalTrend.copy(communityCount = 5)), "communityCount")
    rejects(
      Validators.researcherTemporalDelta(
        temporalDelta.copy(fromWindow = TimeWindow(2005, 2015))
      ),
      "fromWindow/toWindow",
      "consecutive"
    )
    rejects(
      Validators.researcherTemporalDelta(temporalDelta.copy(from = None, to = None)),
      "from/to"
    )
    rejects(
      Validators.researcherTemporalDelta(temporalDelta.copy(allYearsRank = 0)),
      "allYearsRank"
    )
    rejects(
      Validators.researcherTemporalDelta(
        temporalDelta.copy(to = temporalDelta.to.map(_.copy(maximumCoauthorsOnOnePaper = 3)))
      ),
      "to.maximumCoauthorsOnOnePaper"
    )
    // A researcher absent from the earlier window.
    assertEquals(Validators.researcherTemporalDelta(temporalDelta.copy(from = None)), Vector.empty)
  }

  test("fact records: ordered top lists, distinct IDs, and windowed works") {
    rejects(
      Validators.researcherFact(
        researcherFact.copy(topCoauthors = researcherFact.topCoauthors.reverse)
      ),
      "topCoauthors",
      "count descending"
    )
    rejects(
      Validators.researcherFact(researcherFact.copy(topCoauthors = Vector(CoauthorCount(R1, 1)))),
      "topCoauthors",
      "itself"
    )
    rejects(
      Validators.communityFact(communityFact.copy(topMembers = communityFact.topMembers.reverse)),
      "topMembers",
      "descending"
    )
    rejects(Validators.workFact(workFact.copy(year = 2019)), "year", "inside window")
    rejects(Validators.workFact(workFact.copy(teamSize = 4)), "teamSize")
    rejects(
      Validators.workFact(workFact.copy(authorResearcherIds = Vector(R1, R1), teamSize = 2)),
      "authorResearcherIds",
      "duplicates"
    )
    rejects(
      Validators.pathFact(pathFact.copy(displayNames = Vector("Josiah Carberry"))),
      "displayNames"
    )
    val notConnected = pathFact.copy(
      pathEvidenceId = pathNotConnected.pathEvidenceId,
      status = PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH,
      hopCount = None,
      researcherIds = Vector.empty,
      displayNames = Vector.empty,
      totalJointPublicationCount = 0,
      firstCollaborationYear = None,
      lastCollaborationYear = None,
      representativeWorkIds = Vector.empty
    )
    assertEquals(Validators.pathFact(notConnected), Vector.empty)
    rejects(
      Validators.pathFact(notConnected.copy(totalJointPublicationCount = 1)),
      "totalJointPublicationCount"
    )
  }

  // ---- manifests ------------------------------------------------------------------------------

  test("graph run manifest: recomputed run ID and the required match-decision-v4 input") {
    val v = Validators.graphRunManifest
    assert(v(graphRunManifest.copy(graphPolicyVersion = "graph-v2")).exists {
      case StableIdMismatch("graphRunId", GraphRunIdValue, _) => true
      case _                                                  => false
    })
    rejects(
      v(graphRunManifest.copy(inputSchemaVersions = Map("matchDecision" -> "match-decision-v3"))),
      "inputSchemaVersions.matchDecision",
      SchemaVersions.MatchDecision
    )
    rejects(
      v(graphRunManifest.copy(inputSchemaVersions = Map.empty)),
      "inputSchemaVersions.matchDecision"
    )
    rejects(
      v(graphRunManifest.copy(inputPolicyVersions = Map.empty)),
      "inputPolicyVersions.entityResolution"
    )
    rejects(
      v(
        graphRunManifest.copy(windows =
          graphRunManifest.windows :+ NamedWindow(WindowId, TimeWindow(2000, 2001))
        )
      ),
      "windows",
      "distinct"
    )
    rejects(
      v(graphRunManifest.copy(counters = Map("selfPairsDropped" -> -1L))),
      "counters.selfPairsDropped"
    )
    rejects(
      v(
        graphRunManifest.copy(invariants =
          graphRunManifest.invariants ++ graphRunManifest.invariants
        )
      ),
      "invariants"
    )
    assert(v(graphRunManifest.copy(inputRuns = Map("hadoop" -> "run-1"))).exists {
      case MalformedStableId("inputRuns.hadoop", "run-1", _) => true
      case _                                                 => false
    })
  }

  test("load manifest: relative paths under the table, SHA-256 digests, known schema versions") {
    val table = loadManifest.tables.head
    def withTable(t: LoadTable) = Validators.loadManifest(loadManifest.copy(tables = Vector(t)))
    rejects(withTable(table.copy(path = "/abs/edges")), "tables[0].path")
    rejects(withTable(table.copy(path = "edges/../secrets")), "tables[0].path")
    rejects(withTable(table.copy(path = "s3://bucket/edges")), "tables[0].path")
    rejects(
      withTable(table.copy(files = Vector(table.files.head.copy(path = "nodes/part-0.parquet")))),
      "tables[0].files[0].path",
      "under the table path"
    )
    assert(
      withTable(table.copy(files = Vector(table.files.head.copy(sha256 = "sha256:" + ParquetSha))))
        .exists {
          case MalformedStableId("tables[0].files[0].sha256", _, _) => true; case _ => false
        }
    )
    rejects(withTable(table.copy(schemaVersion = "coauthor-edge-v2")), "tables[0].schemaVersion")
    rejects(withTable(table.copy(files = Vector.empty)), "tables[0].files", "rows need")
    rejects(
      Validators.loadManifest(loadManifest.copy(tables = Vector(table, table))),
      "tables",
      "distinct"
    )
    rejects(Validators.loadManifest(loadManifest.copy(tables = Vector.empty)), "tables")
  }
