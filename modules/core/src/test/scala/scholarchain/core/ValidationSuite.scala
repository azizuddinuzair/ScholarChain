package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators
import scholarchain.core.wire.SchemaVersions

class ValidationSuite extends munit.FunSuite:

  test("every sample record is valid") {
    val results = Map(
      "work" -> Validators.work(work),
      "canonicalResearcher" -> Validators.canonicalResearcher(canonicalResearcher),
      "authorship" -> Validators.authorship(authorship),
      "publicationTeam" -> Validators.publicationTeam(publicationTeam),
      "pairCandidate" -> Validators.coauthorPairCandidate(pairCandidate),
      "coauthorEdge" -> Validators.coauthorEdge(coauthorEdge),
      "metrics" -> Validators.researcherMetrics(metrics),
      "venue" -> Validators.venue(venue),
      "institution" -> Validators.institution(institution),
      "topic" -> Validators.topic(topic),
      "matchCandidate" -> Validators.matchCandidate(matchCandidate),
      "matchDecision" -> Validators.matchDecision(matchDecision),
      "graphNode" -> Validators.graphNode(graphNode),
      "graphEdge" -> Validators.graphEdge(graphEdge),
      "evidenceItem" -> Validators.evidenceItem(evidenceItem),
      "evidenceBundle" -> Validators.evidenceBundle(evidenceBundle),
      "queryPlan" -> Validators.queryPlan(queryPlan),
      "answerClaim" -> Validators.answerClaim(answerClaim),
      "answerResponse" -> Validators.answerResponse(answerResponse),
      "runManifest" -> Validators.runManifest(runManifest)
    )
    results.foreach((name, es) => assertEquals(es, Vector.empty, s"$name: ${es.map(_.message)}"))
  }

  // ---- missing provenance ----------------------------------------------------------------

  test("rejects a missing provenance on every provenance-carrying record type") {
    val cases = Vector(
      Validators.work(work.copy(provenance = null)),
      Validators.coauthorEdge(coauthorEdge.copy(provenance = null)),
      Validators.researcherMetrics(metrics.copy(provenance = null)),
      Validators.matchDecision(matchDecision.copy(provenance = null)),
      Validators.evidenceItem(evidenceItem.copy(provenance = null)),
      Validators.graphEdge(graphEdge.copy(provenance = null)),
      Validators.authorship(authorship.copy(provenance = null))
    )
    cases.foreach(es => assert(es.exists(_.isInstanceOf[MissingProvenance]), es))
  }

  test("rejects incomplete provenance: blank snapshot, malformed run ID, blank source record ID") {
    val p = work.provenance
    val es = Validators.work(
      work.copy(provenance =
        p.copy(sources = Vector(SourceRef(SourceType.DBLP, "", " ")), runId = "run-1")
      )
    )
    assert(es.contains(BlankField("provenance.sources[0].snapshot")), es)
    assert(es.contains(MalformedStableId("provenance.runId", "run-1", "run ID")), es)
    assert(es.contains(BlankField("provenance.sources[0].sourceRecordId")), es)
  }

  test("rejects provenance without any source reference, or with a null one") {
    val empty = Validators.coauthorEdge(
      coauthorEdge.copy(provenance = coauthorEdge.provenance.copy(sources = Vector.empty))
    )
    assert(
      empty.contains(InvalidField("provenance.sources", "must list at least one source reference")),
      empty
    )
    val nullSources = Validators.researcherMetrics(
      metrics.copy(provenance = metrics.provenance.copy(sources = null))
    )
    assert(
      nullSources.exists {
        case InvalidField("provenance.sources", _) => true
        case _                                     => false
      },
      nullSources
    )
    val nullRef =
      Validators.venue(venue.copy(provenance = venue.provenance.copy(sources = Vector(null))))
    assert(nullRef.contains(BlankField("provenance.sources[0]")), nullRef)
  }

  test("merged records list every source; sources must be distinct and in canonical order") {
    val sources = canonicalResearcher.provenance.sources
    // Merged from two DBLP person names (two DBLP records) and an ORCID record.
    assertEquals(
      sources.map(_.dataset),
      Vector(SourceType.DBLP, SourceType.DBLP, SourceType.ORCID)
    )
    assertEquals(sources.map(_.snapshot), Vector(Snapshot, Snapshot, OrcidSnapshot))
    assertEquals(Validators.canonicalResearcher(canonicalResearcher), Vector.empty)
    val orderError =
      InvalidField(
        "provenance.sources",
        "must be distinct and in canonical order (dataset, sourceRecordId, snapshot)"
      )
    val reversed = canonicalResearcher.copy(provenance =
      canonicalResearcher.provenance.copy(sources = sources.reverse)
    )
    assert(Validators.canonicalResearcher(reversed).contains(orderError))
    val duplicated = canonicalResearcher.copy(provenance =
      canonicalResearcher.provenance.copy(sources = sources :+ sources.last)
    )
    assert(Validators.canonicalResearcher(duplicated).contains(orderError))
    assertEquals(SourceRef.canonical(sources.reverse ++ sources), sources)
  }

  test("a WorkRecord names exactly one source, which matches its source fields") {
    val extra = SourceRef(SourceType.OPENALEX, "W1", Snapshot)
    val two = Validators.work(
      work.copy(provenance = work.provenance.copy(sources = work.provenance.sources :+ extra))
    )
    assert(
      two.contains(
        InvalidField("provenance.sources", "a WorkRecord is read from exactly one source record")
      ),
      two
    )
    val mismatch = Validators.work(work.copy(source = SourceType.OPENALEX, sourceRecordId = "W9"))
    assert(mismatch.contains(InvalidField("source", "must equal provenance.sources[0].dataset")))
    assert(mismatch.exists {
      case InvalidField("sourceRecordId", _) => true
      case _                                 => false
    })
  }

  test("rejects records whose policy-dependent provenance lacks a policy version") {
    val es = Validators.coauthorEdge(
      coauthorEdge.copy(provenance = coauthorEdge.provenance.copy(policyVersion = None))
    )
    assert(es.exists {
      case InvalidField("provenance.policyVersion", _) => true
      case _                                           => false
    })
  }

  // ---- confidence ------------------------------------------------------------------------

  test("rejects confidence above 1, below 0, and NaN; accepts the bounds 0 and 1") {
    Vector(1.0000001, -0.01, Double.NaN, Double.PositiveInfinity).foreach { c =>
      val es = Validators.matchDecision(matchDecision.copy(confidence = c))
      assert(
        es.exists {
          case ConfidenceOutOfRange("confidence", v) => v.equals(c)
          case _                                     => false
        },
        s"$c -> $es"
      )
    }
    assertEquals(Validators.matchDecision(matchDecision.copy(confidence = 0.0)), Vector.empty)
    assertEquals(Validators.matchDecision(matchDecision.copy(confidence = 1.0)), Vector.empty)
  }

  test("match decisions: the feature set version is required and is a version token") {
    Vector("", " ", "MF-V2", "mf v2", "-mf", "mf-v2\n", null).foreach { v =>
      val es = Validators.matchDecision(matchDecision.copy(featureSetVersion = v))
      assert(es.size == 1 && es.head.message.startsWith("featureSetVersion: "), s"'$v': $es")
    }
    assertEquals(
      Validators.matchDecision(matchDecision.copy(featureSetVersion = "mf-v3.1")),
      Vector.empty
    )
    // The feature set version is independent of the LLM model in provenance.modelVersion.
    val withModel = matchDecision.copy(
      provenance = matchDecision.provenance.copy(modelVersion = Some("qwen2.5:3b"))
    )
    assertEquals(Validators.matchDecision(withModel), Vector.empty)
  }

  test("confidence range applies to authorship, identity, and candidate scores") {
    assert(
      Validators
        .authorship(authorship.copy(matchConfidence = 1.5))
        .contains(ConfidenceOutOfRange("matchConfidence", 1.5))
    )
    assert(
      Validators
        .canonicalResearcher(canonicalResearcher.copy(identityConfidence = -0.1))
        .contains(ConfidenceOutOfRange("identityConfidence", -0.1))
    )
    assert(
      Validators
        .matchCandidate(matchCandidate.copy(score = Some(2.0)))
        .contains(ConfidenceOutOfRange("score", 2.0))
    )
  }

  // ---- schema versions ---------------------------------------------------------------------

  test("rejects an unsupported schema version") {
    Vector("work-v1", "work-v3").foreach { v =>
      val es = Validators.work(
        work.copy(schemaVersion = v, provenance = work.provenance.copy(schemaVersion = v))
      )
      assert(
        es.contains(UnsupportedSchemaVersion("WorkRecord", v, Set(SchemaVersions.Work))),
        s"$v: $es"
      )
    }
    val edge = Validators.coauthorEdge(coauthorEdge.copy(schemaVersion = "coauthor-edge-v0"))
    assert(edge.exists(_.isInstanceOf[UnsupportedSchemaVersion]), edge)
  }

  test("rejects a provenance schema version that differs from the record's") {
    val es = Validators.researcherMetrics(
      metrics.copy(provenance = metrics.provenance.copy(schemaVersion = "work-v2"))
    )
    assert(
      es.contains(
        SchemaVersionMismatch("ResearcherMetrics", SchemaVersions.ResearcherMetrics, "work-v2")
      ),
      es
    )
  }

  // ---- malformed stable IDs ----------------------------------------------------------------

  test("rejects malformed work, researcher, mention, edge, evidence, and chunk IDs") {
    assert(
      Validators
        .work(work.copy(workId = "doi:not-a-doi"))
        .contains(MalformedStableId("workId", "doi:not-a-doi", "work ID"))
    )
    val badOrcid = "orcid:0000-0002-1825-0098"
    assert(
      Validators
        .authorship(authorship.copy(researcherId = badOrcid))
        .contains(MalformedStableId("researcherId", badOrcid, "researcher ID"))
    )
    assert(
      Validators
        .authorship(authorship.copy(mentionId = "sc:mention:XYZ"))
        .contains(MalformedStableId("mentionId", "sc:mention:XYZ", "mention ID"))
    )
    assert(
      Validators
        .coauthorEdge(coauthorEdge.copy(edgeId = "edge-1"))
        .contains(MalformedStableId("edgeId", "edge-1", "coauthor edge ID"))
    )
    assert(
      Validators
        .evidenceItem(evidenceItem.copy(evidenceId = "ev-work-33"))
        .contains(MalformedStableId("evidenceId", "ev-work-33", "evidence ID"))
    )
    assert(
      Validators
        .evidenceItem(evidenceItem.copy(chunkId = Some("chunk 1")))
        .contains(MalformedStableId("chunkId", "chunk 1", "chunk ID"))
    )
    assert(
      Validators
        .researcherMetrics(metrics.copy(componentId = "cc 1"))
        .contains(MalformedStableId("componentId", "cc 1", "component ID"))
    )
  }

  test("rejects a well-formed edge ID that was not computed from the record") {
    val otherEdge = "sc:coauthor-edge:" + "0" * 64
    val es = Validators.coauthorEdge(coauthorEdge.copy(edgeId = otherEdge))
    assert(es.contains(StableIdMismatch("edgeId", otherEdge, EdgeId)), es)
    val otherGraph = "sc:graph-edge:" + "0" * 64
    val ges = Validators.graphEdge(graphEdge.copy(edgeId = otherGraph))
    assert(ges.contains(StableIdMismatch("edgeId", otherGraph, GraphEdgeIdValue)), ges)
    val rm = Validators.runManifest(runManifest.copy(attempt = 2))
    assert(rm.exists(_.isInstanceOf[StableIdMismatch]), rm)
    val zero = Validators.runManifest(runManifest.copy(attempt = 0))
    assert(zero.contains(InvalidField("attempt", "must be >= 1")), zero)
  }

  // ---- pair order and self-pairs ------------------------------------------------------------

  test("rejects non-canonical pair order on edges, pair candidates, and undirected graph edges") {
    assert(
      Validators
        .coauthorEdge(coauthorEdge.copy(researcherA = R2, researcherB = R1))
        .contains(NonCanonicalPairOrder("researcherA/researcherB", R2, R1))
    )
    assert(
      Validators
        .coauthorPairCandidate(pairCandidate.copy(researcherA = R2, researcherB = R1))
        .contains(NonCanonicalPairOrder("researcherA/researcherB", R2, R1))
    )
    assert(
      Validators
        .graphEdge(graphEdge.copy(fromId = R2, toId = R1))
        .contains(NonCanonicalPairOrder("fromId/toId", R2, R1))
    )
  }

  test("directed graph edges keep their direction and are not canonicalized") {
    val ev = Vector(WorkDoi)
    val id = scholarchain.core.ids.GraphEdgeId
      .of(EdgeType.AUTHORED, R2, WorkDoi, GraphPolicy, ev)
      .toOption
      .get
    val directed = graphEdge.copy(
      edgeId = id,
      edgeType = EdgeType.AUTHORED,
      fromId = R2,
      toId = WorkDoi,
      sourceEvidence = ev
    )
    assertEquals(Validators.graphEdge(directed), Vector.empty)
  }

  test("rejects self-pairs") {
    assert(
      Validators
        .coauthorEdge(coauthorEdge.copy(researcherB = R1))
        .contains(SelfPair("researcherA/researcherB", R1))
    )
    assert(
      Validators
        .coauthorPairCandidate(pairCandidate.copy(researcherB = R1))
        .contains(SelfPair("researcherA/researcherB", R1))
    )
    assert(
      Validators.graphEdge(graphEdge.copy(toId = R1)).contains(SelfPair("fromId/toId", R1))
    )
    assert(
      Validators
        .matchDecision(matchDecision.copy(sourceId = R1))
        .contains(SelfPair("sourceId/targetId", R1))
    )
  }

  // ---- time windows ------------------------------------------------------------------------

  test("rejects time windows whose start year is after the end year") {
    val bad = TimeWindow(2025, 2021)
    assertEquals(Validators.timeWindow(bad), Vector(InvalidTimeWindow("window", 2025, 2021)))
    assertEquals(Validators.timeWindow(TimeWindow(2021, 2021)), Vector.empty)
    assert(
      Validators
        .coauthorEdge(coauthorEdge.copy(window = bad))
        .contains(InvalidTimeWindow("window", 2025, 2021))
    )
    assert(
      Validators
        .researcherMetrics(metrics.copy(window = bad))
        .contains(InvalidTimeWindow("window", 2025, 2021))
    )
    assert(
      Validators
        .queryPlan(queryPlan.copy(window = bad))
        .contains(InvalidTimeWindow("window", 2025, 2021))
    )
    assert(
      Validators
        .answerResponse(answerResponse.copy(window = bad))
        .contains(InvalidTimeWindow("window", 2025, 2021))
    )
  }

  test("rejects collaboration years outside the edge window") {
    val es = Validators.coauthorEdge(coauthorEdge.copy(firstCollaborationYear = 2019))
    assert(es.exists {
      case InvalidField("firstCollaborationYear/lastCollaborationYear", _) => true
      case _                                                               => false
    })
  }

  // ---- metric consistency ------------------------------------------------------------------

  test("rejects metrics that break C <= W <= T, A = T / P, or component size >= C + 1") {
    def fields(es: Vector[ValidationError]) = es.collect { case InvalidField(f, _) => f }
    assert(
      fields(Validators.researcherMetrics(metrics.copy(weightedDegree = 1)))
        .contains("weightedDegree")
    )
    assert(
      fields(Validators.researcherMetrics(metrics.copy(weightedDegree = 5)))
        .contains("totalCoauthorOccurrences")
    )
    assert(
      fields(Validators.researcherMetrics(metrics.copy(averageCoauthorsPerPaper = 2.5)))
        .contains("averageCoauthorsPerPaper")
    )
    assert(
      fields(Validators.researcherMetrics(metrics.copy(componentSize = 2)))
        .contains("componentSize")
    )
    assert(
      fields(Validators.researcherMetrics(metrics.copy(maximumTeamWorkIds = Vector.empty)))
        .contains("maximumTeamWorkIds")
    )
  }

  test("metric rules: each impossible value is rejected with its own field and reason (m5)") {
    def rejects(m: ResearcherMetrics, field: String, reasonPart: String): Unit =
      val es = Validators.researcherMetrics(m)
      assert(
        es.exists {
          case InvalidField(f, r) => f == field && r.contains(reasonPart)
          case _                  => false
        },
        s"expected $field ($reasonPart): ${es.map(_.message)}"
      )
    // Negative counts.
    rejects(metrics.copy(publicationCount = -1), "publicationCount", ">= 1")
    rejects(metrics.copy(distinctCoauthorCount = -1), "distinctCoauthorCount", ">= 0")
    rejects(metrics.copy(totalCoauthorOccurrences = -1), "totalCoauthorOccurrences", ">= 0")
    rejects(metrics.copy(weightedDegree = -1), "weightedDegree", ">= 0")
    rejects(metrics.copy(componentSize = 0), "componentSize", ">= 1")
    // Reviewer's failure input: M_r = -1 with a non-empty maximumTeamWorkIds.
    rejects(metrics.copy(maximumCoauthorsOnOnePaper = -1), "maximumCoauthorsOnOnePaper", ">= 0")
    // M_r >= A_r (T_r <= M_r * P_r): P=2, T=4, A=2, so M=1 is impossible.
    rejects(
      metrics.copy(maximumCoauthorsOnOnePaper = 1),
      "maximumCoauthorsOnOnePaper",
      "averageCoauthorsPerPaper"
    )
    // M_r <= T_r.
    rejects(
      metrics.copy(maximumCoauthorsOnOnePaper = 5),
      "maximumCoauthorsOnOnePaper",
      "<= totalCoauthorOccurrences"
    )
    // W_r <= C_r * P_r: C=1, P=2 allows at most W=2.
    rejects(
      metrics.copy(distinctCoauthorCount = 1, crossCommunityDegree = Some(1), coreness = Some(1)),
      "weightedDegree",
      "distinctCoauthorCount * publicationCount"
    )
    // Max-team works: distinct and at most P_r.
    rejects(
      metrics.copy(maximumTeamWorkIds = Vector(WorkDoi, WorkDoi)),
      "maximumTeamWorkIds",
      "duplicates"
    )
    rejects(
      metrics.copy(maximumTeamWorkIds = Vector(WorkDoi, WorkDblp2024, "openalex:W1")),
      "maximumTeamWorkIds",
      "more works than publicationCount"
    )
    // A researcher without coauthors sits alone in its component.
    rejects(
      metrics.copy(
        distinctCoauthorCount = 0,
        weightedDegree = 0,
        crossCommunityDegree = Some(0),
        coreness = Some(0),
        componentSize = 2
      ),
      "componentSize",
      "without coauthors"
    )
    // Ratios outside [0, 1] or NaN.
    Vector(-0.1, 1.1, Double.NaN).foreach(p =>
      rejects(
        metrics.copy(participationCoefficient = Some(p)),
        "participationCoefficient",
        "[0, 1]"
      )
    )
    Vector(-1.0, Double.PositiveInfinity, Double.NaN).foreach(b =>
      rejects(metrics.copy(approximateBetweenness = Some(b)), "approximateBetweenness", ">= 0")
    )
    rejects(metrics.copy(averageCoauthorsPerPaper = Double.NaN), "averageCoauthorsPerPaper", "")
    // Community-dependent measures.
    rejects(metrics.copy(crossCommunityDegree = Some(3)), "crossCommunityDegree", "[0, C_r]")
    rejects(metrics.copy(crossCommunityDegree = Some(-1)), "crossCommunityDegree", "[0, C_r]")
    rejects(metrics.copy(communityId = None), "crossCommunityDegree", "needs a communityId")
    rejects(metrics.copy(communityId = None), "participationCoefficient", "needs a communityId")
    // Coreness in [0, C_r].
    rejects(metrics.copy(coreness = Some(3)), "coreness", "[0, C_r]")
    rejects(metrics.copy(coreness = Some(-1)), "coreness", "[0, C_r]")
  }

  test("metric rules accept boundary values (v3: M_r = C_r, W_r = T_r, PC_r = 1 - 1/C_r)") {
    // P=2, C=2: every work has both coauthors (M = C = 2, T = W = 4 = C * P), and the two
    // coauthors sit in two different other communities (PC = 1 - 1/2).
    val boundary = metrics.copy(
      maximumCoauthorsOnOnePaper = 2,
      totalCoauthorOccurrences = 4,
      averageCoauthorsPerPaper = 2.0,
      weightedDegree = 4,
      crossCommunityDegree = Some(2),
      distinctOtherCommunityCount = Some(2),
      participationCoefficient = Some(0.5),
      bridgeScore = Some(0.5),
      approximateBetweenness = Some(0.0),
      coreness = Some(0)
    )
    assertEquals(Validators.researcherMetrics(boundary), Vector.empty)
    // A single-author researcher: its only work reaches M = 0, so it is the max-team work.
    val isolated = metrics.copy(
      publicationCount = 1,
      distinctCoauthorCount = 0,
      totalCoauthorOccurrences = 0,
      averageCoauthorsPerPaper = 0.0,
      maximumCoauthorsOnOnePaper = 0,
      maximumTeamWorkIds = Vector(WorkDoi),
      maximumTeamWorkCount = 1,
      weightedDegree = 0,
      componentSize = 1,
      inLargestComponent = false,
      communitySize = Some(1),
      approximateBetweenness = None,
      crossCommunityDegree = Some(0),
      distinctOtherCommunityCount = Some(0),
      participationCoefficient = Some(0.0),
      bridgeScore = Some(0.0),
      coreness = Some(0)
    )
    assertEquals(Validators.researcherMetrics(isolated), Vector.empty)
    // Without any community measure.
    val noCommunity = isolated.copy(
      communityId = None,
      communitySize = None,
      crossCommunityDegree = None,
      distinctOtherCommunityCount = None,
      participationCoefficient = None,
      bridgeScore = None
    )
    assertEquals(Validators.researcherMetrics(noCommunity), Vector.empty)
  }

  test("metric rules v3: each new impossible value is rejected with its own field") {
    def rejects(m: ResearcherMetrics, field: String, reasonPart: String): Unit =
      val es = Validators.researcherMetrics(m)
      assert(
        es.exists {
          case InvalidField(f, r) => f == field && r.contains(reasonPart)
          case _                  => false
        },
        s"expected $field ($reasonPart): ${es.map(_.message)}"
      )
    // M_r counts distinct canonical researchers, so M_r > C_r is impossible.
    rejects(
      metrics
        .copy(maximumCoauthorsOnOnePaper = 3, totalCoauthorOccurrences = 5, weightedDegree = 3),
      "maximumCoauthorsOnOnePaper",
      "<= distinctCoauthorCount"
    )
    // Max-team works: never empty, sorted, at most the full count, count in [1, P].
    rejects(metrics.copy(maximumTeamWorkIds = Vector.empty), "maximumTeamWorkIds", "at least one")
    rejects(
      metrics.copy(maximumTeamWorkIds = Vector(WorkDoi, WorkDblp2024)),
      "maximumTeamWorkIds",
      "sorted"
    )
    rejects(metrics.copy(maximumTeamWorkCount = 1), "maximumTeamWorkIds", "maximumTeamWorkCount")
    rejects(metrics.copy(maximumTeamWorkCount = 0), "maximumTeamWorkCount", "[1, publicationCount]")
    rejects(metrics.copy(maximumTeamWorkCount = 3), "maximumTeamWorkCount", "[1, publicationCount]")
    // Community size inside the component; community fields need a community.
    rejects(metrics.copy(communitySize = Some(4)), "communitySize", "[1, componentSize]")
    rejects(metrics.copy(communitySize = Some(0)), "communitySize", "[1, componentSize]")
    rejects(metrics.copy(communityId = None), "communitySize", "needs a communityId")
    rejects(metrics.copy(communityId = None), "distinctOtherCommunityCount", "communityId")
    // Distinct other communities in [0, crossCommunityDegree], 0 exactly when the degree is 0.
    rejects(
      metrics.copy(distinctOtherCommunityCount = Some(2)),
      "distinctOtherCommunityCount",
      "crossCommunityDegree"
    )
    rejects(
      metrics.copy(distinctOtherCommunityCount = Some(0)),
      "distinctOtherCommunityCount",
      "0 exactly when"
    )
    // PC_r <= 1 - 1/C_r; 0 when C_r <= 1; 0 when no coauthor is in another community.
    rejects(
      metrics.copy(participationCoefficient = Some(0.6), bridgeScore = Some(0.6)),
      "participationCoefficient",
      "1 - 1/C_r"
    )
    rejects(
      metrics.copy(
        distinctCoauthorCount = 1,
        weightedDegree = 2,
        maximumCoauthorsOnOnePaper = 1,
        totalCoauthorOccurrences = 2,
        averageCoauthorsPerPaper = 1.0,
        coreness = Some(1),
        participationCoefficient = Some(0.5),
        bridgeScore = Some(0.5)
      ),
      "participationCoefficient",
      "0 when C_r <= 1"
    )
    rejects(
      metrics.copy(crossCommunityDegree = Some(0), distinctOtherCommunityCount = Some(0)),
      "participationCoefficient",
      "own community"
    )
    // bridgeScore is the participation coefficient.
    rejects(metrics.copy(bridgeScore = Some(0.25)), "bridgeScore", "participationCoefficient")
    rejects(
      metrics.copy(participationCoefficient = None),
      "bridgeScore",
      "participationCoefficient"
    )
    // Window ID form, community ID form, and a graph policy version.
    assert(
      Validators
        .researcherMetrics(metrics.copy(windowId = "Window 1"))
        .exists {
          case MalformedStableId("windowId", "Window 1", _) => true
          case _                                            => false
        }
    )
    assert(
      Validators
        .researcherMetrics(metrics.copy(communityId = Some("community-17")))
        .contains(MalformedStableId("communityId", "community-17", "community ID"))
    )
    rejects(
      metrics.copy(provenance = metrics.provenance.copy(policyVersion = None)),
      "provenance.policyVersion",
      "required"
    )
  }

  // ---- runtime records ---------------------------------------------------------------------

  test("rejects VERIFIED claims without evidence and UNCERTAIN claims without uncertainty") {
    assert(
      Validators
        .answerClaim(answerClaim.copy(evidenceIds = Vector.empty))
        .exists(_ == InvalidField("evidenceIds", "a VERIFIED claim must cite evidence"))
    )
    val uncertain = answerClaim.copy(verificationStatus = VerificationStatus.UNCERTAIN)
    assert(Validators.answerClaim(uncertain).exists {
      case InvalidField("uncertainty", _) => true
      case _                              => false
    })
    assertEquals(
      Validators.answerClaim(uncertain.copy(uncertainty = Some("identity ambiguous"))),
      Vector.empty
    )
  }

  test("rejects evidence text whose hash does not match") {
    val es = Validators.evidenceItem(evidenceItem.copy(text = Some("changed text")))
    assert(es.contains(InvalidField("textHash", "must equal TextHash.of(text)")), es)
  }

  test("rejects answers that reference unknown claim IDs") {
    val bad = answerResponse.copy(claims = Vector.empty)
    assert(Validators.answerResponse(bad).exists {
      case InvalidField("researchers[0].claimIds", _) => true
      case _                                          => false
    })
  }
