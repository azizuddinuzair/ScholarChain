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
    roundTrip(graphNode)
    roundTrip(graphEdge)
    roundTrip(evidenceItem)
    roundTrip(evidenceBundle)
    roundTrip(queryPlan)
    roundTrip(answerClaim)
    roundTrip(answerResponse)
    roundTrip(runManifest)
  }

  test("frozen wire example: WorkRecord (work-v2)")(frozen("work-v2.json", work))
  test(
    "frozen wire example: CanonicalResearcher merged from two sources (canonical-researcher-v2)"
  )(
    frozen("canonical-researcher-v2.json", canonicalResearcher)
  )
  test("frozen wire example: CoauthorEdge (coauthor-edge-v2)")(
    frozen("coauthor-edge-v2.json", coauthorEdge)
  )
  test("frozen wire example: ResearcherMetrics (researcher-metrics-v2)")(
    frozen("researcher-metrics-v2.json", metrics)
  )
  test("frozen wire example: MatchDecision (match-decision-v2)")(
    frozen("match-decision-v2.json", matchDecision)
  )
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
    val obj = ujson.read(fixture("coauthor-edge-v2.json"))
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
      withField(fixture("coauthor-edge-v2.json"), "schemaVersion", "coauthor-edge-v3")
    )
    assertEquals(
      es,
      Left(
        Vector(
          UnsupportedSchemaVersion("CoauthorEdge", "coauthor-edge-v3", Set("coauthor-edge-v2"))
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
        withoutField(fixture("researcher-metrics-v2.json"), "provenance")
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
    val json = withField(fixture("match-decision-v2.json"), "confidence", 1.2)
    assertEquals(
      Wire.decode[MatchDecision](json),
      Left(Vector(ConfidenceOutOfRange("confidence", 1.2)))
    )
  }

  test("decoding runs validation: a swapped pair in valid JSON is rejected") {
    val obj = ujson.read(fixture("coauthor-edge-v2.json"))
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
    assertEquals(summon[WireContract[CoauthorEdge]].schemaVersion, "coauthor-edge-v2")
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
      assert(c.hasProvenance && c.schemaVersion.endsWith("-v2"), c.recordType)
      assertEquals(c.supportedVersions, Set(c.schemaVersion), c.recordType)
    }
    assertEquals(SchemaVersions.retired.keySet, withProvenance.map(_.schemaVersion).toSet)
  }
