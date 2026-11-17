package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import org.apache.spark.sql.Row

import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

import FixtureRun.table

/** Contract tests: every row of every table jobs 1 to 4 write maps to its core record, passes the
  * core validator (Wire.encode validates), round-trips through the wire codec, and carries the
  * graph run's provenance. The graph run manifest decodes as graph-run-manifest-v1.
  */
class OutputContractSuite extends SparkSuite:
  private def check[T](relative: String, version: String, expectedRows: Int, f: Row => T)(using
      c: WireContract[T]
  ): Vector[T] =
    val rows = table(relative)
    assertEquals(rows.size, expectedRows, relative)
    val records = rows.map(f)
    records.foreach { r =>
      val json = Wire.encode(r).fold(e => fail(s"$relative row invalid: $e"), identity)
      assertEquals(Wire.decode[T](json), Right(r), relative)
    }
    assert(rows.forall(_.getAs[String]("schemaVersion") == version), relative)
    val provenance = rows.map(RecordRows.provenance)
    assert(provenance.forall(_.runId == FixtureRun.result.graphRunId), relative)
    assert(provenance.forall(_.policyVersion.contains("graph-v1")), relative)
    records

  test("nodes/type=researcher rows are canonical-researcher-v3 records") {
    val rs =
      check("nodes/type=researcher", SchemaVersions.CanonicalResearcher, 21, RecordRows.researcher)
    assert(
      rs.forall(r =>
        r.provenance.sources == Vector(
          SourceRef(SourceType.DBLP, r.researcherId, GraphFixture.Snapshot)
        )
      )
    )
  }

  test("edges/type=resolves-to rows are mention-resolution-v1 records") {
    check(
      "edges/type=resolves-to",
      SchemaVersions.MentionResolution,
      34,
      RecordRows.mentionResolution
    )
  }

  test("edges/type=authored rows are authorship-v2 records") {
    check("edges/type=authored", SchemaVersions.Authorship, 34, RecordRows.authorship)
  }

  test("work, venue, topic, and institution nodes are core records with re-stamped provenance") {
    val works = check("nodes/type=work", SchemaVersions.Work, 14, RecordRows.work)
    // Source references are kept from the Hadoop record; only the run and policy change.
    assert(
      works.forall(w =>
        w.provenance.sources == Vector(
          SourceRef(SourceType.DBLP, w.sourceRecordId, GraphFixture.Snapshot)
        )
      )
    )
    check("nodes/type=venue", SchemaVersions.Venue, 1, RecordRows.venue)
    check("nodes/type=topic", SchemaVersions.Topic, 1, RecordRows.topic)
    check("nodes/type=institution", SchemaVersions.Institution, 1, RecordRows.institution)
  }

  test(
    "coauthor edges and support rows are coauthor-edge-v3 and coauthor-edge-support-v1 records"
  ) {
    check("edges/type=coauthor", SchemaVersions.CoauthorEdge, 19 + 7 + 13, RecordRows.coauthorEdge)
    check(
      "edges/type=coauthor-support",
      SchemaVersions.CoauthorEdgeSupport,
      50,
      RecordRows.coauthorEdgeSupport
    )
  }

  test("metrics tables are researcher-metrics-v3 and component-summary-v1 records") {
    val m = check(
      "metrics/type=researcher",
      SchemaVersions.ResearcherMetrics,
      21 + 7 + 17,
      RecordRows.researcherMetrics
    )
    // A full run fills every job 6 to 8 field; betweenness is never computed in Phase 6.
    assert(
      m.forall(x =>
        x.communityId.isDefined && x.communitySize.isDefined && x.coreness.isDefined &&
          x.participationCoefficient.isDefined && x.bridgeScore == x.participationCoefficient &&
          x.crossCommunityDegree.isDefined && x.distinctOtherCommunityCount.isDefined &&
          x.approximateBetweenness.isEmpty
      )
    )
    check(
      "metrics/type=component-summary",
      SchemaVersions.ComponentSummary,
      3,
      RecordRows.componentSummary
    )
  }

  test("job 5 tables: path-evidence-v1 and distance-estimate-v1 records") {
    val paths = check(
      "path-evidence",
      SchemaVersions.PathEvidence,
      FixtureRun.result.paths.get.evidence.size,
      RecordRows.pathEvidence
    )
    // The written table equals the records the job built (and hands to the path facts).
    assertEquals(
      paths.sortBy(_.pathEvidenceId),
      FixtureRun.result.paths.get.evidence.sortBy(_.pathEvidenceId)
    )
    check(
      "metrics/type=distance-estimate",
      SchemaVersions.DistanceEstimate,
      1,
      RecordRows.distanceEstimate
    )
  }

  test("job 6 tables: community-v1 and community-link-v1 records") {
    check("metrics/type=community", SchemaVersions.Community, 9 + 3 + 7, RecordRows.community)
    check("edges/type=community-link", SchemaVersions.CommunityLink, 1, RecordRows.communityLink)
  }

  test("job 9 tables: temporal-trend-v1 and researcher-temporal-delta-v1 records") {
    check("metrics/type=temporal-trend", SchemaVersions.TemporalTrend, 3, RecordRows.temporalTrend)
    check(
      "metrics/type=researcher-temporal-delta",
      SchemaVersions.ResearcherTemporalDelta,
      5,
      RecordRows.researcherTemporalDelta
    )
  }

  test("job 10 tables: researcher, community, path, and work fact records") {
    check(
      "semantic-summaries/type=researcher-fact",
      SchemaVersions.ResearcherFact,
      21 + 7 + 17,
      RecordRows.researcherFact
    )
    check(
      "semantic-summaries/type=community-fact",
      SchemaVersions.CommunityFact,
      9 + 3 + 7,
      RecordRows.communityFact
    )
    check(
      "semantic-summaries/type=path-fact",
      SchemaVersions.PathFact,
      FixtureRun.result.paths.get.evidence.size,
      RecordRows.pathFact
    )
    check(
      "semantic-summaries/type=work-fact",
      SchemaVersions.WorkFact,
      13 + 4 + 9,
      RecordRows.workFact
    )
  }

  test("windowed tables are partitioned by window ID in window=<id> directories") {
    for t <- Seq(
        "edges/type=coauthor",
        "edges/type=coauthor-support",
        "metrics/type=researcher",
        "metrics/type=component-summary",
        "metrics/type=community",
        "metrics/type=temporal-trend",
        "semantic-summaries/type=researcher-fact",
        "semantic-summaries/type=community-fact",
        "semantic-summaries/type=work-fact"
      )
    do
      val dirs = Files
        .list(Paths.get(s"${FixtureRun.result.runDir}/$t"))
        .toArray
        .map(_.toString.split('/').last)
        .filter(_.startsWith("window="))
        .toSet
      assertEquals(dirs, Set("window=all-years", "window=w2000", "window=w2010"), t)
  }

  test(
    "the graph run manifest is a valid graph-run-manifest-v1 with inputs, counters, and stages"
  ) {
    val text = new String(
      Files.readAllBytes(Paths.get(s"${FixtureRun.result.runDir}/${GraphPipeline.ManifestFile}")),
      StandardCharsets.UTF_8
    )
    val m = Wire.decode[GraphRunManifest](text).fold(e => fail(s"manifest invalid: $e"), identity)
    assertEquals(m.graphRunId, FixtureRun.result.graphRunId)
    assertEquals(
      m.inputRuns,
      Map("hadoop" -> GraphFixture.hadoopRunId, "entityResolution" -> GraphFixture.erRunId)
    )
    assertEquals(m.inputSchemaVersions("matchDecision"), "match-decision-v4")
    assertEquals(m.inputPolicyVersions("entityResolution"), "er-v1")
    assertEquals(m.codeVersion, "fixture-code")
    assertEquals(m.windows, Vector(GraphFixture.AllYears, GraphFixture.W2000, GraphFixture.W2010))
    assertEquals(m.counters("researchers"), 21L)
    assert(m.invariants.nonEmpty && m.invariants.forall(_.passed))
    assert(m.stageMetrics.nonEmpty)
    assert(FixtureRun.result.runDir.endsWith(s"run=${m.graphRunId.stripPrefix("sc:run:")}"))
  }
