package scholarchain.core

import scala.io.Source

import scholarchain.core.TestData.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

class WireSuite extends munit.FunSuite:

  private def fixture(name: String): String =
    val stream = getClass.getResourceAsStream(s"/wire/$name")
    assert(stream != null, s"missing test resource /wire/$name")
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()

  private def roundTrip[T](value: T)(using c: WireContract[T]): Unit =
    val json =
      Wire.encode(value).fold(es => fail(s"${c.recordType}: ${es.map(_.message)}"), identity)
    assertEquals(Wire.decode[T](json), Right(value), c.recordType)
    // Every wire record carries its schema version as a top-level field.
    assertEquals(ujson.read(json)("schemaVersion").str, c.schemaVersion, c.recordType)

  /** Frozen fixture: decoding gives the sample, and encoding the sample gives the fixture. */
  private def frozen[T](name: String, value: T)(using c: WireContract[T]): Unit =
    val text = fixture(name)
    assertEquals(Wire.decode[T](text), Right(value), s"decode $name")
    val encoded = Wire.encode(value).fold(es => fail(es.map(_.message).mkString), identity)
    assertEquals(ujson.read(encoded), ujson.read(text), s"encode $name")

  test("every record type round-trips through validated JSON") {
    roundTrip(work)
    roundTrip(canonicalResearcher)
    roundTrip(authorship)
    roundTrip(publicationTeam)
    roundTrip(pairCandidate)
    roundTrip(coauthorEdge)
    roundTrip(metrics)
    roundTrip(venue)
    roundTrip(institution)
    roundTrip(topic)
    roundTrip(matchCandidate)
    roundTrip(matchDecision)
    roundTrip(mentionMatchDecision)
    roundTrip(graphNode)
    roundTrip(graphEdge)
    roundTrip(evidenceItem)
    roundTrip(evidenceBundle)
    // query-plan-v3, answer-claim-v2, and answer-response-v2: RuntimeContractsSuite.
    roundTrip(runManifest)
    roundTrip(mentionMatchCandidate)
    roundTrip(profileMatchCandidate)
    roundTrip(unscoredMatchCandidate)
    roundTrip(authorPaper)
    roundTrip(mentionTeam)
    roundTrip(mentionPair)
    roundTrip(orcidProfile)
    roundTrip(openAlexProfile)
    roundTrip(workText)
    roundTrip(reject)
    roundTrip(unmergedResearcher)
    roundTrip(mentionResolution)
    roundTrip(idConflictResearcher)
    roundTrip(homonymMentionResolution)
    roundTrip(edgeSupport)
    roundTrip(componentSummary)
    roundTrip(community)
    roundTrip(communityLink)
    roundTrip(pathEvidence)
    roundTrip(pathNotConnected)
    roundTrip(distanceEstimate)
    roundTrip(temporalTrend)
    roundTrip(temporalDelta)
    roundTrip(researcherFact)
    roundTrip(communityFact)
    roundTrip(pathFact)
    roundTrip(workFact)
    roundTrip(graphRunManifest)
    roundTrip(loadManifest)
  }

  test("frozen wire example: AuthorPaperRecord (author-paper-v1)")(
    frozen("author-paper-v1.json", authorPaper)
  )
  test("frozen wire example: MentionTeam (mention-team-v1)")(
    frozen("mention-team-v1.json", mentionTeam)
  )
  test("frozen wire example: MentionPairCandidate (mention-pair-candidate-v1)")(
    frozen("mention-pair-candidate-v1.json", mentionPair)
  )
  test("frozen wire example: SourceAuthorProfile (source-author-profile-v1)")(
    frozen("source-author-profile-v1.json", orcidProfile)
  )
  test("frozen wire example: WorkText (work-text-v1)")(frozen("work-text-v1.json", workText))
  test("frozen wire example: RejectRecord (reject-v1, no provenance)")(
    frozen("reject-v1.json", reject)
  )
  test("frozen wire example: mention-to-mention MatchCandidate (match-candidate-v4)")(
    frozen("match-candidate-v4.json", mentionMatchCandidate)
  )
  test("frozen wire example: MatchCandidate with a missing score written as null (v4)")(
    frozen("match-candidate-v4-unscored.json", unscoredMatchCandidate)
  )

  test("match-candidate-v4: an absent score must be written as null, a zero as 0.0") {
    // Omitting the field is not the canonical wire form.
    val omitted = withoutField(fixture("match-candidate-v4-unscored.json"), "score")
    Wire.decode[MatchCandidate](omitted) match
      case Left(Vector(MalformedJson("MatchCandidate", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
    val zero = withField(fixture("match-candidate-v4-unscored.json"), "score", 0.0)
    assertEquals(
      Wire.decode[MatchCandidate](zero),
      Right(unscoredMatchCandidate.copy(score = Some(0.0)))
    )
    assertEquals(
      ujson.read(Wire.encode(unscoredMatchCandidate).toOption.get)("score"),
      ujson.Null
    )
    // A missing feature set version is malformed; a blank one fails validation.
    val noVersion = withoutField(fixture("match-candidate-v4.json"), "featureSetVersion")
    Wire.decode[MatchCandidate](noVersion) match
      case Left(Vector(MalformedJson("MatchCandidate", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
    val blank = withField(fixture("match-candidate-v4.json"), "featureSetVersion", "")
    assert(Wire.decode[MatchCandidate](blank).isLeft)
  }

  test("old-version payloads: a frozen match-candidate-v3 example is rejected, not migrated") {
    rejectedAsRetired[MatchCandidate]("match-candidate-v3.json", "match-candidate-v3")
    // The v3 shape relabelled as v4 lacks featureSetVersion, so it is malformed.
    val obj = ujson.read(fixture("match-candidate-v3.json"))
    obj("schemaVersion") = SchemaVersions.MatchCandidate
    obj("provenance")("schemaVersion") = SchemaVersions.MatchCandidate
    Wire.decode[MatchCandidate](ujson.write(obj)) match
      case Left(Vector(MalformedJson("MatchCandidate", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
  }

  test("old-version payloads: a frozen match-candidate-v2 example is rejected, not migrated") {
    rejectedAsRetired[MatchCandidate]("match-candidate-v2.json", "match-candidate-v2")
    assertEquals(
      SchemaVersions.retired(SchemaVersions.MatchCandidate),
      Set("match-candidate-v1", "match-candidate-v2", "match-candidate-v3")
    )
    // The v2 shape relabelled as the current version lacks sourceKind, targetKind, and
    // featureSetVersion, so it is malformed.
    val obj = ujson.read(fixture("match-candidate-v2.json"))
    obj("schemaVersion") = SchemaVersions.MatchCandidate
    obj("provenance")("schemaVersion") = SchemaVersions.MatchCandidate
    Wire.decode[MatchCandidate](ujson.write(obj)) match
      case Left(Vector(MalformedJson("MatchCandidate", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
  }

  test("mention-level records: decoding rejects missing provenance and unsupported versions") {
    assertEquals(
      Wire.decode[MentionTeam](withoutField(fixture("mention-team-v1.json"), "provenance")),
      Left(Vector(MissingProvenance("MentionTeam")))
    )
    assertEquals(
      Wire.decode[AuthorPaperRecord](
        withField(fixture("author-paper-v1.json"), "provenance", ujson.Null)
      ),
      Left(Vector(MissingProvenance("AuthorPaperRecord")))
    )
    assertEquals(
      Wire.decode[MentionPairCandidate](
        withField(fixture("mention-pair-candidate-v1.json"), "schemaVersion", "mention-pair-v0")
      ),
      Left(
        Vector(
          UnsupportedSchemaVersion(
            "MentionPairCandidate",
            "mention-pair-v0",
            Set("mention-pair-candidate-v1")
          )
        )
      )
    )
    assertEquals(
      Wire.decode[RejectRecord](withField(fixture("reject-v1.json"), "schemaVersion", "reject-v2")),
      Left(Vector(UnsupportedSchemaVersion("RejectRecord", "reject-v2", Set("reject-v1"))))
    )
    assertEquals(
      Wire.decode[WorkText](withoutField(fixture("work-text-v1.json"), "schemaVersion")),
      Left(Vector(MissingSchemaVersion("WorkText")))
    )
  }

  test(
    "mention-level records: a researcher ID field or identity outcome is not part of the shape"
  ) {
    def malformed(r: Either[Vector[ValidationError], ?]): Boolean = r match
      case Left(Vector(MalformedJson(_, _))) => true
      case _                                 => false
    assert(
      malformed(
        Wire.decode[AuthorPaperRecord](
          withField(fixture("author-paper-v1.json"), "researcherId", R1)
        )
      )
    )
    assert(
      malformed(
        Wire.decode[SourceAuthorProfile](
          withField(fixture("source-author-profile-v1.json"), "identityStatus", "ACCEPTED")
        )
      )
    )
    // A reject carries no provenance field at all.
    assert(
      malformed(
        Wire.decode[RejectRecord](
          withField(
            fixture("reject-v1.json"),
            "provenance",
            ujson.read(fixture("work-v2.json"))("provenance")
          )
        )
      )
    )
  }

  test("decoding runs mention-level validation: a swapped mention pair is rejected") {
    val obj = ujson.read(fixture("mention-pair-candidate-v1.json"))
    obj("mentionA") = Mention1
    obj("positionA") = 1
    obj("mentionB") = Mention2
    obj("positionB") = 2
    val result = Wire.decode[MentionPairCandidate](ujson.write(obj))
    assertEquals(
      result,
      Left(Vector(NonCanonicalPairOrder("mentionA/mentionB", Mention1, Mention2)))
    )
  }

  test("decoding preserves mention order in a team; a reordered team is rejected") {
    val obj = ujson.read(fixture("mention-team-v1.json"))
    assertEquals(obj("mentionIds").arr.map(_.str).toVector, Vector(Mention0, Mention1, Mention2))
    obj("mentionIds") = ujson.Arr(Mention0, Mention2, Mention1)
    val result = Wire.decode[MentionTeam](ujson.write(obj))
    assert(
      result.left.exists(_.exists {
        case StableIdMismatch("mentionIds[1]", Mention2, Mention1) => true
        case _                                                     => false
      }),
      result
    )
  }

  test("new enum values are written as their exact case names") {
    val c = ujson.read(Wire.encode(profileMatchCandidate).toOption.get)
    assertEquals(c("sourceKind").str, "MENTION")
    assertEquals(c("targetKind").str, "SOURCE_AUTHOR_PROFILE")
    val r = ujson.read(Wire.encode(reject).toOption.get)
    assertEquals(r("reasonCode").str, "MISSING_REQUIRED_FIELD")
    assertEquals(r("sourceType").str, "DBLP")
    val t = ujson.read(Wire.encode(workText).toOption.get)
    assertEquals(t("textType").str, "ABSTRACT")
    val p = ujson.read(Wire.encode(orcidProfile).toOption.get)
    assertEquals(p("affiliations")(0)("kind").str, "EMPLOYMENT")
    assertEquals(p("affiliations")(1)("kind").str, "EDUCATION")
  }

  test("frozen wire example: WorkRecord (work-v2)")(frozen("work-v2.json", work))
  test(
    "frozen wire example: CanonicalResearcher merged from two DBLP names (canonical-researcher-v3)"
  )(
    frozen("canonical-researcher-v3.json", canonicalResearcher)
  )
  test("frozen wire example: CoauthorEdge with window ID and support pointer (coauthor-edge-v3)")(
    frozen("coauthor-edge-v3.json", coauthorEdge)
  )
  test("frozen wire example: ResearcherMetrics with bridge fields (researcher-metrics-v3)")(
    frozen("researcher-metrics-v3.json", metrics)
  )

  // ---- Phase 6 graph contracts ---------------------------------------------------------------

  test("frozen wire example: MentionResolution (mention-resolution-v1)")(
    frozen("mention-resolution-v1.json", mentionResolution)
  )

  // Phase 6 repair 01, rulings H1 and H2: the two new merge statuses on both records that carry one.
  test(
    "frozen wire example: CanonicalResearcher REJECTED_ID_CONFLICT (canonical-researcher-v3)"
  )(
    frozen("canonical-researcher-v3-rejected-id-conflict.json", idConflictResearcher)
  )

  test("frozen wire example: MentionResolution REJECTED_HOMONYM (mention-resolution-v1)")(
    frozen("mention-resolution-v1-rejected-homonym.json", homonymMentionResolution)
  )

  test("the new merge statuses are written and read as their exact case names") {
    MergeStatus.values
      .filter(s => s == MergeStatus.REJECTED_ID_CONFLICT || s == MergeStatus.REJECTED_HOMONYM)
      .foreach { s =>
        val r = idConflictResearcher.copy(mergeStatus = s)
        val json = Wire.encode(r).fold(es => fail(es.map(_.message).mkString), identity)
        assertEquals(ujson.read(json)("mergeStatus").str, s.toString)
        assertEquals(Wire.decode[CanonicalResearcher](json), Right(r))
        val m = homonymMentionResolution.copy(mergeStatus = s)
        val mJson = Wire.encode(m).fold(es => fail(es.map(_.message).mkString), identity)
        assertEquals(ujson.read(mJson)("mergeStatus").str, s.toString)
        assertEquals(Wire.decode[MentionResolution](mJson), Right(m))
      }
    assertEquals(
      MergeStatus.valueOf("REJECTED_ID_CONFLICT"),
      MergeStatus.REJECTED_ID_CONFLICT
    )
    assertEquals(MergeStatus.valueOf("REJECTED_HOMONYM"), MergeStatus.REJECTED_HOMONYM)
  }
  test("frozen wire example: CoauthorEdgeSupport (coauthor-edge-support-v1)")(
    frozen("coauthor-edge-support-v1.json", edgeSupport)
  )
  test("frozen wire example: ComponentSummary (component-summary-v1)")(
    frozen("component-summary-v1.json", componentSummary)
  )
  test("frozen wire example: CommunityRecord (community-v1)")(
    frozen("community-v1.json", community)
  )
  test("frozen wire example: CommunityLink (community-link-v1)")(
    frozen("community-link-v1.json", communityLink)
  )
  test("frozen wire example: PathEvidence (path-evidence-v1)")(
    frozen("path-evidence-v1.json", pathEvidence)
  )
  test("frozen wire example: DistanceEstimate (distance-estimate-v1)")(
    frozen("distance-estimate-v1.json", distanceEstimate)
  )
  test("frozen wire example: TemporalTrendRow (temporal-trend-v1)")(
    frozen("temporal-trend-v1.json", temporalTrend)
  )
  test("frozen wire example: ResearcherTemporalDelta (researcher-temporal-delta-v1)")(
    frozen("researcher-temporal-delta-v1.json", temporalDelta)
  )
  test("frozen wire example: ResearcherFact (researcher-fact-v1)")(
    frozen("researcher-fact-v1.json", researcherFact)
  )
  test("frozen wire example: CommunityFact (community-fact-v1)")(
    frozen("community-fact-v1.json", communityFact)
  )
  test("frozen wire example: PathFact (path-fact-v1)")(frozen("path-fact-v1.json", pathFact))
  test("frozen wire example: WorkFact (work-fact-v1)")(frozen("work-fact-v1.json", workFact))
  test("frozen wire example: GraphRunManifest (graph-run-manifest-v1, no provenance)")(
    frozen("graph-run-manifest-v1.json", graphRunManifest)
  )
  test("frozen wire example: LoadManifest (load-manifest-v1, no provenance)")(
    frozen("load-manifest-v1.json", loadManifest)
  )

  test("old-version payloads: frozen v2 researcher, edge, and metrics examples are rejected") {
    rejectedAsRetired[CanonicalResearcher](
      "canonical-researcher-v2.json",
      "canonical-researcher-v2"
    )
    rejectedAsRetired[CoauthorEdge]("coauthor-edge-v2.json", "coauthor-edge-v2")
    rejectedAsRetired[ResearcherMetrics]("researcher-metrics-v2.json", "researcher-metrics-v2")
    // The v2 shapes relabelled as v3 lack the v3 fields, so they are malformed.
    Vector(
      ("canonical-researcher-v2.json", SchemaVersions.CanonicalResearcher),
      ("coauthor-edge-v2.json", SchemaVersions.CoauthorEdge),
      ("researcher-metrics-v2.json", SchemaVersions.ResearcherMetrics)
    ).foreach { (name, current) =>
      val obj = ujson.read(fixture(name))
      obj("schemaVersion") = current
      obj("provenance")("schemaVersion") = current
      val json = ujson.write(obj)
      val result = name match
        case n if n.startsWith("canonical") => Wire.decode[CanonicalResearcher](json)
        case n if n.startsWith("coauthor")  => Wire.decode[CoauthorEdge](json)
        case _                              => Wire.decode[ResearcherMetrics](json)
      result match
        case Left(Vector(MalformedJson(_, _))) => ()
        case other => fail(s"$name relabelled: expected MalformedJson: $other")
    }
  }

  test("graph schema versions: each new record has its own v1 version; manifests have none") {
    val expected = Vector(
      (summon[WireContract[MentionResolution]], "mention-resolution-v1", true),
      (summon[WireContract[CoauthorEdgeSupport]], "coauthor-edge-support-v1", true),
      (summon[WireContract[ComponentSummary]], "component-summary-v1", true),
      (summon[WireContract[CommunityRecord]], "community-v1", true),
      (summon[WireContract[CommunityLink]], "community-link-v1", true),
      (summon[WireContract[PathEvidence]], "path-evidence-v1", true),
      (summon[WireContract[DistanceEstimate]], "distance-estimate-v1", true),
      (summon[WireContract[TemporalTrendRow]], "temporal-trend-v1", true),
      (summon[WireContract[ResearcherTemporalDelta]], "researcher-temporal-delta-v1", true),
      (summon[WireContract[ResearcherFact]], "researcher-fact-v1", true),
      (summon[WireContract[CommunityFact]], "community-fact-v1", true),
      (summon[WireContract[PathFact]], "path-fact-v1", true),
      (summon[WireContract[WorkFact]], "work-fact-v1", true),
      (summon[WireContract[GraphRunManifest]], "graph-run-manifest-v1", false),
      (summon[WireContract[LoadManifest]], "load-manifest-v1", false)
    )
    expected.foreach { (c, version, hasProvenance) =>
      assertEquals(c.schemaVersion, version, c.recordType)
      assertEquals(c.hasProvenance, hasProvenance, c.recordType)
      assertEquals(c.supportedVersions, Set(version), c.recordType)
      assert(SchemaVersions.all.contains(version), version)
      assert(!SchemaVersions.retired.contains(version), version)
    }
    assertEquals(SchemaVersions.graph, expected.map(_._2))
  }

  test("graph records: decoding rejects missing provenance and unsupported versions") {
    assertEquals(
      Wire.decode[PathEvidence](withoutField(fixture("path-evidence-v1.json"), "provenance")),
      Left(Vector(MissingProvenance("PathEvidence")))
    )
    assertEquals(
      Wire.decode[MentionResolution](
        withField(fixture("mention-resolution-v1.json"), "schemaVersion", "mention-resolution-v2")
      ),
      Left(
        Vector(
          UnsupportedSchemaVersion(
            "MentionResolution",
            "mention-resolution-v2",
            Set("mention-resolution-v1")
          )
        )
      )
    )
    // A manifest carries no provenance field at all.
    def malformed(r: Either[Vector[ValidationError], ?]): Boolean = r match
      case Left(Vector(MalformedJson(_, _))) => true
      case _                                 => false
    assert(
      malformed(
        Wire.decode[GraphRunManifest](
          withField(
            fixture("graph-run-manifest-v1.json"),
            "provenance",
            ujson.read(fixture("work-v2.json"))("provenance")
          )
        )
      )
    )
    // A metrics row without its window ID is malformed.
    assert(
      malformed(
        Wire.decode[ResearcherMetrics](
          withoutField(fixture("researcher-metrics-v3.json"), "windowId")
        )
      )
    )
  }

  test("decoding runs graph validation: a support row with another edge's ID is rejected") {
    val json = withField(fixture("coauthor-edge-support-v1.json"), "edgeId", Edge23)
    assertEquals(
      Wire.decode[CoauthorEdgeSupport](json),
      Left(Vector(StableIdMismatch("edgeId", Edge23, EdgeId)))
    )
  }

  test("decoding runs graph validation: a path hop that skips a researcher is rejected") {
    val obj = ujson.read(fixture("path-evidence-v1.json"))
    obj("researcherIds") = ujson.Arr(R1, R3, R2)
    val result = Wire.decode[PathEvidence](ujson.write(obj))
    assert(result.isLeft, result)
    assert(
      result.left.exists(_.exists {
        case InvalidField("researcherIds", r) => r.contains("end at the target")
        case _                                => false
      }),
      result
    )
  }

  test("graph enums are written as their exact case names") {
    val r = ujson.read(Wire.encode(canonicalResearcher).toOption.get)
    assertEquals(r("mergeStatus").str, "MERGED")
    val m = ujson.read(Wire.encode(mentionResolution).toOption.get)
    assertEquals(m("resolutionPath").str, "ACCEPTED_LINK_MERGE")
    assertEquals(
      m("acceptedMatchPaths").arr.map(_.str).toVector,
      Vector("EXACT_ID", "PROBABILISTIC")
    )
    val p = ujson.read(Wire.encode(pathNotConnected).toOption.get)
    assertEquals(p("status").str, "NOT_CONNECTED_WITHIN_MAX_DEPTH")
    assertEquals(p("hopCount"), ujson.Null)
    assertEquals(p("selections").arr.map(_.str).toVector, Vector("TOP_K", "EXPLICIT"))
    assertEquals(ujson.read(Wire.encode(loadManifest).toOption.get)("target").str, "NEPTUNE")
    assertEquals(
      MergeStatus.values.map(_.toString).toVector,
      Vector(
        "UNMERGED",
        "MERGED",
        "REJECTED_OVERSIZE",
        "REJECTED_CONFLICT",
        "REJECTED_ID_CONFLICT",
        "REJECTED_HOMONYM"
      )
    )
    assertEquals(
      LoadTarget.values.map(_.toString).toVector,
      Vector("NEPTUNE", "DYNAMODB", "S3_VECTORS", "S3")
    )
  }
  test("frozen wire example: MatchDecision (match-decision-v4)")(
    frozen("match-decision-v4.json", matchDecision)
  )

  test("frozen wire example: mention-to-mention LLM-adjudicated MatchDecision (match-decision-v4)")(
    frozen("match-decision-v4-mention-pair.json", mentionMatchDecision)
  )

  test("match-decision-v4 writes endpoint kinds and the match path as exact enum names") {
    val json = ujson.read(Wire.encode(mentionMatchDecision).toOption.get)
    assertEquals(json("sourceKind").str, "MENTION")
    assertEquals(json("targetKind").str, "MENTION")
    assertEquals(json("matchPath").str, "LLM_ADJUDICATED")
    assertEquals(
      MatchPath.values.map(p => upickle.default.write(p)).toVector,
      Vector(
        "\"EXACT_ID\"",
        "\"DETERMINISTIC_BIBLIOGRAPHIC\"",
        "\"PROBABILISTIC\"",
        "\"LLM_ADJUDICATED\""
      )
    )
    val unknownPath = withField(fixture("match-decision-v4.json"), "matchPath", "HEURISTIC")
    assert(Wire.decode[MatchDecision](unknownPath).isLeft)
    val noPath = withoutField(fixture("match-decision-v4.json"), "matchPath")
    Wire.decode[MatchDecision](noPath) match
      case Left(Vector(MalformedJson("MatchDecision", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
  }

  test("old-version payloads: a frozen match-decision-v3 example is rejected, not migrated") {
    rejectedAsRetired[MatchDecision]("match-decision-v3.json", "match-decision-v3")
    assertEquals(
      SchemaVersions.retired(SchemaVersions.MatchDecision),
      Set("match-decision-v1", "match-decision-v2", "match-decision-v3")
    )
    // The v3 shape relabelled as v4 lacks sourceKind, targetKind, and matchPath: malformed.
    val obj = ujson.read(fixture("match-decision-v3.json"))
    obj("schemaVersion") = SchemaVersions.MatchDecision
    obj("provenance")("schemaVersion") = SchemaVersions.MatchDecision
    Wire.decode[MatchDecision](ujson.write(obj)) match
      case Left(Vector(MalformedJson("MatchDecision", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
  }

  test("old-version payloads: a frozen match-decision-v2 example is rejected, not migrated") {
    rejectedAsRetired[MatchDecision]("match-decision-v2.json", "match-decision-v2")
    // The v2 shape relabelled as v4 lacks featureSetVersion and the v4 fields: malformed.
    val obj = ujson.read(fixture("match-decision-v2.json"))
    obj("schemaVersion") = SchemaVersions.MatchDecision
    obj("provenance")("schemaVersion") = SchemaVersions.MatchDecision
    Wire.decode[MatchDecision](ujson.write(obj)) match
      case Left(Vector(MalformedJson("MatchDecision", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
  }

  test("match decisions carry a feature set version on the wire") {
    assertEquals(
      ujson.read(Wire.encode(matchDecision).toOption.get)("featureSetVersion").str,
      "mf-v2"
    )
    val noVersion = withoutField(fixture("match-decision-v4.json"), "featureSetVersion")
    Wire.decode[MatchDecision](noVersion) match
      case Left(Vector(MalformedJson("MatchDecision", _))) => ()
      case other => fail(s"expected MalformedJson: $other")
    val blank = withField(fixture("match-decision-v4.json"), "featureSetVersion", "")
    assert(Wire.decode[MatchDecision](blank).isLeft)
  }
  test("frozen wire example: EvidenceItem (evidence-v2)")(frozen("evidence-v2.json", evidenceItem))
  test("frozen wire example: RunManifest (run-manifest-v1, unchanged)")(
    frozen("run-manifest-v1.json", runManifest)
  )

  /** Policy: retired versions are rejected, never migrated (SchemaVersions scaladoc). */
  private def rejectedAsRetired[T](name: String, oldVersion: String)(using
      c: WireContract[T]
  ): Unit =
    assert(SchemaVersions.retired(c.schemaVersion).contains(oldVersion), oldVersion)
    assertEquals(
      Wire.decode[T](fixture(name)),
      Left(Vector(UnsupportedSchemaVersion(c.recordType, oldVersion, Set(c.schemaVersion)))),
      name
    )

  test("old-version payloads: every frozen v1 example is rejected, not migrated") {
    rejectedAsRetired[WorkRecord]("work-v1.json", "work-v1")
    rejectedAsRetired[CoauthorEdge]("coauthor-edge-v1.json", "coauthor-edge-v1")
    rejectedAsRetired[ResearcherMetrics]("researcher-metrics-v1.json", "researcher-metrics-v1")
    rejectedAsRetired[MatchDecision]("match-decision-v1.json", "match-decision-v1")
    rejectedAsRetired[EvidenceItem]("evidence-v1.json", "evidence-v1")
  }

  test("old-version payloads: a v1 provenance shape relabelled as v2 is malformed") {
    // The v1 single-source provenance does not satisfy the v2 shape even with a v2 label.
    val obj = ujson.read(fixture("coauthor-edge-v1.json"))
    obj("schemaVersion") = SchemaVersions.CoauthorEdge
    obj("provenance")("schemaVersion") = SchemaVersions.CoauthorEdge
    Wire.decode[CoauthorEdge](ujson.write(obj)) match
      case Left(Vector(MalformedJson("CoauthorEdge", _))) => ()
      case other                                          => fail(s"expected MalformedJson: $other")
  }

  test("decoding rejects an empty provenance source list") {
    val obj = ujson.read(fixture("coauthor-edge-v3.json"))
    obj("provenance")("sources") = ujson.Arr()
    assertEquals(
      Wire.decode[CoauthorEdge](ujson.write(obj)),
      Left(
        Vector(InvalidField("provenance.sources", "must list at least one source reference"))
      )
    )
  }

  private def withField(json: String, field: String, value: ujson.Value): String =
    val obj = ujson.read(json)
    obj(field) = value
    ujson.write(obj)

  private def withoutField(json: String, field: String): String =
    val obj = ujson.read(json)
    obj.obj.remove(field)
    ujson.write(obj)

  test("decoding rejects an unsupported schema version before reading the record") {
    val es = Wire.decode[CoauthorEdge](
      withField(fixture("coauthor-edge-v3.json"), "schemaVersion", "coauthor-edge-v4")
    )
    assertEquals(
      es,
      Left(
        Vector(
          UnsupportedSchemaVersion("CoauthorEdge", "coauthor-edge-v4", Set("coauthor-edge-v3"))
        )
      )
    )
  }

  test("decoding rejects a missing schema version") {
    assertEquals(
      Wire.decode[WorkRecord](withoutField(fixture("work-v2.json"), "schemaVersion")),
      Left(Vector(MissingSchemaVersion("WorkRecord")))
    )
  }

  test("decoding rejects a missing or null provenance") {
    assertEquals(
      Wire.decode[ResearcherMetrics](
        withoutField(fixture("researcher-metrics-v3.json"), "provenance")
      ),
      Left(Vector(MissingProvenance("ResearcherMetrics")))
    )
    assertEquals(
      Wire.decode[EvidenceItem](withField(fixture("evidence-v2.json"), "provenance", ujson.Null)),
      Left(Vector(MissingProvenance("EvidenceItem")))
    )
  }

  test("decoding rejects unknown fields, wrong types, and non-object JSON") {
    def malformed(r: Either[Vector[ValidationError], ?]): Boolean = r match
      case Left(Vector(MalformedJson(_, _))) => true
      case _                                 => false
    assert(malformed(Wire.decode[WorkRecord](withField(fixture("work-v2.json"), "extra", "x"))))
    assert(malformed(Wire.decode[WorkRecord](withField(fixture("work-v2.json"), "year", "2023"))))
    assert(malformed(Wire.decode[WorkRecord](withoutField(fixture("work-v2.json"), "arxivId"))))
    assert(malformed(Wire.decode[WorkRecord](withField(fixture("work-v2.json"), "year", "twenty"))))
    assert(malformed(Wire.decode[WorkRecord]("[1, 2]")))
    assert(malformed(Wire.decode[WorkRecord]("{not json")))
  }

  test("decoding runs validation: an out-of-range confidence in valid JSON is rejected") {
    val json = withField(fixture("match-decision-v4.json"), "confidence", 1.2)
    assertEquals(
      Wire.decode[MatchDecision](json),
      Left(Vector(ConfidenceOutOfRange("confidence", 1.2)))
    )
  }

  test("decoding runs validation: a swapped pair in valid JSON is rejected") {
    val obj = ujson.read(fixture("coauthor-edge-v3.json"))
    obj("researcherA") = R2
    obj("researcherB") = R1
    val result = Wire.decode[CoauthorEdge](ujson.write(obj))
    assert(
      result.left.exists(_.contains(NonCanonicalPairOrder("researcherA/researcherB", R2, R1))),
      result
    )
  }

  test("encoding refuses an invalid record") {
    val result = Wire.encode(coauthorEdge.copy(researcherB = R1))
    assert(result.left.exists(_.contains(SelfPair("researcherA/researcherB", R1))), result)
  }

  test("enum values are written as their exact case names") {
    val json = ujson.read(Wire.encode(matchDecision).toOption.get)
    assertEquals(json("decision").str, "ACCEPTED")
    assertEquals(json("entityKind").str, "RESEARCHER")
    assertEquals(json("provenance")("sources")(0)("dataset").str, "DBLP")
  }

  test("schema versions are distinct and each record type uses its own") {
    assertEquals(SchemaVersions.all.distinct.size, SchemaVersions.all.size)
    assertEquals(summon[WireContract[EvidenceItem]].schemaVersion, "evidence-v2")
    assertEquals(summon[WireContract[CoauthorEdge]].schemaVersion, "coauthor-edge-v3")
    assertEquals(summon[WireContract[WorkRecord]].supportedVersions, Set("work-v2"))
    assertEquals(summon[WireContract[RunManifest]].schemaVersion, "run-manifest-v1")
    // Every provenance-carrying record moved to v2 with the multi-source provenance change.
    val withProvenance = Vector(
      summon[WireContract[WorkRecord]],
      summon[WireContract[CanonicalResearcher]],
      summon[WireContract[AuthorshipRecord]],
      summon[WireContract[PublicationTeam]],
      summon[WireContract[CoauthorPairCandidate]],
      summon[WireContract[CoauthorEdge]],
      summon[WireContract[ResearcherMetrics]],
      summon[WireContract[Venue]],
      summon[WireContract[Institution]],
      summon[WireContract[Topic]],
      summon[WireContract[MatchCandidate]],
      summon[WireContract[MatchDecision]],
      summon[WireContract[GraphNode]],
      summon[WireContract[GraphEdge]],
      summon[WireContract[EvidenceItem]],
      summon[WireContract[EvidenceBundle]]
    )
    withProvenance.foreach { c =>
      // MatchCandidate moved on to v3 (typed endpoint kinds, Phase 4 step 3d), then to v4
      // (feature set version and optional score, Phase 5). MatchDecision moved on to v3 (feature
      // set version, Phase 5 Session B step 3b), then to v4 (typed endpoint kinds and match path,
      // step 5a).
      // CanonicalResearcher, CoauthorEdge, and ResearcherMetrics moved on to v3 (Phase 6 graph
      // contracts).
      val expectedSuffix = c.recordType match
        case "MatchCandidate"                                             => "-v4"
        case "MatchDecision"                                              => "-v4"
        case "CanonicalResearcher" | "CoauthorEdge" | "ResearcherMetrics" => "-v3"
        case _                                                            => "-v2"
      assert(c.hasProvenance && c.schemaVersion.endsWith(expectedSuffix), c.recordType)
      assertEquals(c.supportedVersions, Set(c.schemaVersion), c.recordType)
    }
    // Phase 9 moved the three runtime records without provenance to v2 as well, and the query
    // audit record to v2 (pre-emptive routing before step 5), v3 (repair 04 part 2), and v4
    // (repair 05), and the LLM spend ledger to v2 (repair 04) and v3 (repair 05). Phase 10 Session
    // B repair 02 moved the explain view to v2 (traceId).
    assertEquals(
      SchemaVersions.retired.keySet,
      withProvenance.map(_.schemaVersion).toSet ++
        Set(
          SchemaVersions.QueryPlan,
          SchemaVersions.AnswerClaim,
          SchemaVersions.AnswerResponse,
          SchemaVersions.QueryAudit,
          SchemaVersions.LlmSpendLedger,
          SchemaVersions.ExplainView
        )
    )
    assertEquals(summon[WireContract[MatchCandidate]].schemaVersion, "match-candidate-v4")
    assertEquals(summon[WireContract[MatchDecision]].schemaVersion, "match-decision-v4")
  }

  test("mention-level schema versions: each new record type has its own v1 version") {
    val expected = Vector(
      (summon[WireContract[AuthorPaperRecord]], "author-paper-v1", true),
      (summon[WireContract[MentionTeam]], "mention-team-v1", true),
      (summon[WireContract[MentionPairCandidate]], "mention-pair-candidate-v1", true),
      (summon[WireContract[SourceAuthorProfile]], "source-author-profile-v1", true),
      (summon[WireContract[WorkText]], "work-text-v1", true),
      (summon[WireContract[RejectRecord]], "reject-v1", false)
    )
    expected.foreach { (c, version, hasProvenance) =>
      assertEquals(c.schemaVersion, version, c.recordType)
      assertEquals(c.hasProvenance, hasProvenance, c.recordType)
      assertEquals(c.supportedVersions, Set(version), c.recordType)
      assert(SchemaVersions.all.contains(version), version)
      assert(!SchemaVersions.retired.contains(version), version)
    }
  }
