package scholarchain.entityresolutionllm.runner

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.ConfigLoader
import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolutionllm.LlmTestSupport.*
import scholarchain.entityresolutionllm.io.Csv

/** End to end over a small synthetic pipeline run directory (Hadoop Snappy inputs). */
class DecisionRunnerSuite extends munit.FunSuite:

  private def repoRoot: Path =
    Iterator
      .iterate(java.nio.file.Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .get

  private lazy val config =
    // The documented local configuration (placeholders only; no AWS value is needed here).
    ConfigLoader
      .load(Map("SCHOLARCHAIN_CONFIG_FILE" -> "config/local-placeholders.conf"), repoRoot)
      .fold(e => fail(e.toString), identity)

  private val inputManifest = RunManifest
    .create(
      RunInputs(
        "run-manifest-v1",
        "test-pipeline",
        "c0",
        "sha256:" + "0" * 64,
        Map("dblp" -> "s"),
        Map.empty,
        Map.empty
      ),
      1
    )
    .toOption
    .get
  private val runId = inputManifest.runId

  private def prov(schema: String, refs: SourceRef*) =
    Provenance(SourceRef.canonical(refs.toVector), runId, Some("er-v1"), None, None, schema)

  private def ref(t: SourceType, id: String) = SourceRef(t, id, "s")

  private def author(
      src: SourceType,
      rec: String,
      pos: Int,
      name: String,
      orcid: Option[String] = None
  ) =
    AuthorMention(
      MentionId.of(src, rec, pos),
      pos,
      name,
      name.toLowerCase(java.util.Locale.ROOT),
      orcid,
      None,
      None
    )

  private def work(
      src: SourceType,
      rec: String,
      workId: String,
      title: String,
      year: Int,
      authors: Vector[AuthorMention],
      venue: Option[String] = None
  ) =
    WorkRecord(
      SchemaVersions.Work,
      workId,
      src,
      rec,
      title,
      title.toLowerCase(java.util.Locale.ROOT),
      Some(year),
      venue,
      if workId.startsWith("doi:") then Some(workId.stripPrefix("doi:")) else None,
      None,
      Some("inproceedings"),
      authors,
      Vector.empty,
      None,
      prov(SchemaVersions.Work, ref(src, rec))
    )

  private val a20 = work(
    SourceType.DBLP,
    "conf/t/A20",
    "dblp:conf/t/A20",
    "Alpha Systems",
    2020,
    Vector(
      author(SourceType.DBLP, "conf/t/A20", 0, "Wei Zhang"),
      author(SourceType.DBLP, "conf/t/A20", 1, "Ann Lee")
    ),
    Some("dblp-venue:conf/t")
  )
  private val b21 = work(
    SourceType.DBLP,
    "conf/t/B21",
    "dblp:conf/t/B21",
    "Beta Systems",
    2021,
    Vector(author(SourceType.DBLP, "conf/t/B21", 0, "Wei Zhang"))
  )
  private val c22 = work(
    SourceType.DBLP,
    "conf/t/C22",
    "dblp:conf/t/C22",
    "=Gamma, \"quoted\"",
    2022,
    Vector(
      author(SourceType.DBLP, "conf/t/C22", 0, "Bo Chen"),
      author(SourceType.DBLP, "conf/t/C22", 1, "Wei Zhang 0002")
    )
  )
  private val dblpT1 = work(
    SourceType.DBLP,
    "conf/t/T1",
    "doi:10.5555/t.1",
    "Delta",
    2020,
    Vector(author(SourceType.DBLP, "conf/t/T1", 0, "Ann Lee"))
  )
  private val crT1 = work(
    SourceType.CROSSREF,
    "10.5555/t.1",
    "doi:10.5555/t.1",
    "Delta",
    2020,
    Vector(author(SourceType.CROSSREF, "10.5555/t.1", 0, "Ann Lee"))
  )
  private val crT2 = work(
    SourceType.CROSSREF,
    "10.5555/t.2",
    "doi:10.5555/t.2",
    "Epsilon",
    2021,
    Vector(author(SourceType.CROSSREF, "10.5555/t.2", 0, "Bo Chen"))
  )
  private val dblpT9 = work(
    SourceType.DBLP,
    "conf/t/T9",
    "doi:10.5555/t.9",
    "Epsilon",
    2021,
    Vector(author(SourceType.DBLP, "conf/t/T9", 0, "Bo Chen"))
  )

  private val m1 = a20.authors(0).mentionId
  private val m2 = b21.authors(0).mentionId
  private val m3 = c22.authors(1).mentionId

  private def rc(x: String, y: String, f: Map[String, Double], refs: SourceRef*) =
    val (s, t) = if x < y then (x, y) else (y, x)
    MatchCandidate(
      SchemaVersions.MatchCandidate,
      MatchEntityKind.RESEARCHER,
      MatchRefKind.MENTION,
      s,
      MatchRefKind.MENTION,
      t,
      "er-v1/RN/zhang|w",
      "mf-v2",
      f,
      Some(0.9),
      prov(SchemaVersions.MatchCandidate, refs*)
    )

  private def wc(src: WorkRecord, tgt: WorkRecord, f: Map[String, Double]) =
    MatchCandidate(
      SchemaVersions.MatchCandidate,
      MatchEntityKind.WORK,
      MatchRefKind.SOURCE_RECORD,
      s"${src.source}:${src.sourceRecordId}",
      MatchRefKind.WORK,
      tgt.workId,
      "er-v1/WT/x|2020",
      "mf-v2",
      f,
      Some(1.0),
      prov(
        SchemaVersions.MatchCandidate,
        ref(src.source, src.sourceRecordId),
        ref(tgt.source, tgt.sourceRecordId)
      )
    )

  private val name = Map(
    "name_jaro_winkler" -> 1.0,
    "name_token_jaccard" -> 1.0,
    "family_name_equal" -> 1.0,
    "given_names_compatible" -> 1.0
  )
  private val exactR = rc(
    m1,
    m2,
    name + ("id_orcid_agree" -> 1.0) + ("year_gap" -> 1.0),
    ref(SourceType.DBLP, "conf/t/A20"),
    ref(SourceType.DBLP, "conf/t/B21")
  )
  private val homonym = rc(
    m1,
    m3,
    name + ("dblp_suffix_conflict" -> 1.0) + ("year_gap" -> 2.0),
    ref(SourceType.DBLP, "conf/t/A20"),
    ref(SourceType.DBLP, "conf/t/C22")
  )
  private val probR = rc(
    m2,
    m3,
    Map(
      "name_jaro_winkler" -> 0.95,
      "name_token_jaccard" -> 0.5,
      "family_name_equal" -> 1.0,
      "given_names_compatible" -> 1.0,
      "shared_coauthor_count" -> 1.0,
      "coauthor_jaccard" -> 0.1,
      "year_gap" -> 3.0
    ),
    ref(SourceType.DBLP, "conf/t/B21"),
    ref(SourceType.DBLP, "conf/t/C22")
  )
  private val exactW =
    wc(crT1, dblpT1, Map("title_exact" -> 1.0, "id_doi_agree" -> 1.0, "title_token_jaccard" -> 1.0))
  private val conflictW = wc(crT2, dblpT9, Map("title_exact" -> 1.0, "id_doi_conflict" -> 1.0))

  private def enc[T](xs: Seq[T])(using c: scholarchain.core.wire.WireContract[T]) =
    xs.map(x => Wire.encode(x).fold(e => fail(e.toString), identity))

  private def runDir(j06Extra: Seq[MatchCandidate] = Nil, j04Listed: Long = 2): Path =
    val d = Files.createTempDirectory("er-run").resolve("run=" + runId.stripPrefix("sc:run:"))
    writePart(
      d.resolve("J04-exact-join/candidates/match-candidate-v4"),
      "part-r-00000.snappy",
      enc(Seq(exactR, exactW))
    )
    writePart(
      d.resolve("J06-candidates/candidates/match-candidate-v4"),
      "part-r-00000.snappy",
      enc(Seq(exactR, homonym, probR, conflictW) ++ j06Extra)
    )
    writePart(
      d.resolve("J01-dblp-extract/works/work-v2"),
      "part-r-00000.snappy",
      enc(Seq(a20, b21, c22, dblpT1, dblpT9))
    )
    writePart(
      d.resolve("J02-source-normalize/works/work-v2"),
      "part-r-00000.snappy",
      enc(Seq(crT1, crT2))
    )
    writePart(
      d.resolve("J02-source-normalize/profiles/source-author-profile-v1"),
      "part-r-00000.snappy",
      Nil
    )
    val venue = Venue(
      SchemaVersions.Venue,
      "dblp-venue:conf/t",
      "Test Conference",
      "test conference",
      None,
      Vector.empty,
      prov(SchemaVersions.Venue, ref(SourceType.DBLP, "conf/t"))
    )
    writePart(d.resolve("J01-dblp-extract/venues/venue-v2"), "part-r-00000.snappy", enc(Seq(venue)))
    Files.writeString(d.resolve("run-manifest.json"), Wire.encode(inputManifest).toOption.get)
    val outputs = ujson.Obj(
      "format" -> "run-outputs-v1",
      "jobs" -> ujson.Arr(
        ujson.Obj(
          "outputs" -> ujson.Arr(
            ujson.Obj(
              "output" -> "J04-exact-join/candidates/match-candidate-v4",
              "records" -> j04Listed.toDouble
            ),
            ujson.Obj(
              "output" -> "J06-candidates/candidates/match-candidate-v4",
              "records" -> (4 + j06Extra.size).toDouble
            )
          )
        )
      )
    )
    Files.writeString(d.resolve("run-outputs.json"), outputs.render())
    d

  private def params(d: Path, queue: Option[Path], attempt: Int = 1) =
    RunParams(
      d,
      Files.createTempDirectory("t").resolve("target/er-decisions"),
      "test",
      attempt,
      "2026-11-16T00:00:00Z",
      queue,
      300,
      7L
    )

  private def readGz(p: Path): Vector[String] =
    val r = new BufferedReader(
      new InputStreamReader(new GZIPInputStream(Files.newInputStream(p)), StandardCharsets.UTF_8)
    )
    try r.lines.iterator.asScala.toVector
    finally r.close()

  test("every candidate is decided once and written as match-decision-v4 by kind and outcome") {
    val s = DecisionRunner.run(params(runDir(), None), config)
    val c = s.counts
    assertEquals(c.inputRecords, Map("J04" -> 2L, "J06" -> 4L))
    assertEquals((c.overlapSkipped, c.overlapFeatureMismatches, c.total), (1L, 0L, 5L))
    def out(k: MatchEntityKind, o: MatchOutcome) =
      val p = DecisionRunner.outputFile(s.outDir, k, o)
      if Files.exists(p) then
        readGz(p).map(l => Wire.decode[MatchDecision](l).fold(e => fail(e.toString), identity))
      else Vector.empty
    val ra = out(MatchEntityKind.RESEARCHER, MatchOutcome.ACCEPTED)
    assertEquals(
      ra.map(d => (d.sourceKind, d.targetKind, d.matchPath)),
      Vector((MatchRefKind.MENTION, MatchRefKind.MENTION, MatchPath.EXACT_ID))
    )
    assertEquals(
      out(MatchEntityKind.RESEARCHER, MatchOutcome.REJECTED).map(_.matchPath),
      Vector(MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    )
    assertEquals(
      out(MatchEntityKind.RESEARCHER, MatchOutcome.UNRESOLVED).map(_.matchPath),
      Vector(MatchPath.PROBABILISTIC)
    )
    assertEquals(
      out(MatchEntityKind.WORK, MatchOutcome.ACCEPTED).map(_.sourceId),
      Vector("CROSSREF:10.5555/t.1")
    )
    assertEquals(
      out(MatchEntityKind.WORK, MatchOutcome.CONFLICT).map(_.matchPath),
      Vector(MatchPath.EXACT_ID)
    )
    val all = MatchOutcome.values.toVector.flatMap(o =>
      out(MatchEntityKind.RESEARCHER, o) ++ out(MatchEntityKind.WORK, o)
    )
    assert(
      all.forall(d =>
        d.provenance.runId == s.erRunId && d.provenance.modelVersion.isEmpty && d.decidedAt == "2026-11-16T00:00:00Z"
      )
    )
    assert(all.forall(_.matchPath != MatchPath.LLM_ADJUDICATED), "Session B makes no LLM call")
    assert(
      all.forall(d =>
        d.rulesFired.headOption.contains("SCORING_RULES:er-rules-2") &&
          d.provenance.policyVersion.contains("er-v1")
      ),
      "every written decision records the scoring-rules version next to the policy version"
    )
    assertEquals(c.llmEligible.getOrElse(MatchEntityKind.RESEARCHER, 0L), 1L)
    val counts = ujson.read(Files.readString(s.outDir.resolve("counts.json")))
    assertEquals(counts("byEntityKind")("RESEARCHER")("byOutcome")("UNRESOLVED").num, 1.0)
    assertEquals(counts("byEntityKind")("WORK")("byMatchPath")("EXACT_ID").num, 2.0)
    assert(Files.exists(s.outDir.resolve("_SUCCESS")))
    val m =
      Wire.decode[RunManifest](Files.readString(s.outDir.resolve("run-manifest.json"))).toOption.get
    assertEquals((m.runId, m.inputSnapshots("pipeline-run")), (s.erRunId, runId))
    assertEquals(m.policyVersions.get("scoringRules"), Some("er-rules-2"))
  }

  test("a WORK target ID shared by two records is two comparisons, not an overlap") {
    val oaT1 = work(
      SourceType.OPENALEX,
      "W1",
      "doi:10.5555/t.1",
      "Delta",
      2020,
      Vector(author(SourceType.OPENALEX, "W1", 0, "Ann Lee"))
    )
    val other = wc(crT1, oaT1, exactW.features)
    assertEquals((other.sourceId, other.targetId), (exactW.sourceId, exactW.targetId))
    val s = DecisionRunner.run(params(runDir(j06Extra = Seq(other)), None), config)
    assertEquals((s.counts.total, s.counts.overlapSkipped), (6L, 1L))
  }

  test("a stage whose candidate count differs from run-outputs.json fails the run") {
    intercept[DecisionRunner.RunFailure](
      DecisionRunner.run(params(runDir(j04Listed = 3), None), config)
    )
  }

  test("a J06 pair already decided from J04 with different features is counted") {
    val changed = exactR.copy(features = exactR.features + ("venue_jaccard" -> 0.5))
    val d = runDir()
    // Replace J06 with the changed overlap pair.
    writePart(
      d.resolve("J06-candidates/candidates/match-candidate-v4"),
      "part-r-00000.snappy",
      enc(Seq(changed, homonym, probR, conflictW))
    )
    val s = DecisionRunner.run(params(d, None), config)
    assertEquals((s.counts.overlapSkipped, s.counts.overlapFeatureMismatches), (1L, 1L))
  }

  test("an existing output or review queue is never overwritten") {
    val d = runDir()
    val p = params(d, None)
    DecisionRunner.run(p, config)
    intercept[DecisionRunner.RunFailure](DecisionRunner.run(p, config))
    val q = Files.createTempDirectory("queue")
    Files.writeString(q.resolve(ReviewFiles.QueueFile), "labels in progress")
    intercept[DecisionRunner.RunFailure](
      DecisionRunner.run(params(d, Some(q), attempt = 2), config)
    )
    assertEquals(Files.readString(q.resolve(ReviewFiles.QueueFile)), "labels in progress")
    // A partial queue cannot be replaced, even when a run ID is named.
    intercept[DecisionRunner.RunFailure](
      DecisionRunner.run(
        params(d, Some(q), attempt = 3).copy(replaceReviewQueueOf = Some("sc:run:x")),
        config
      )
    )
    assertEquals(Files.readString(q.resolve(ReviewFiles.QueueFile)), "labels in progress")
  }

  test("a review queue is replaced only when its manifest's ER run ID is named") {
    val d = runDir()
    val q = Files.createTempDirectory("queue")
    val first = DecisionRunner.run(params(d, Some(q)), config)
    val before = ReviewFiles.all(q).map(Files.readString(_))
    val wrong = params(d, Some(q), attempt = 2).copy(replaceReviewQueueOf = Some("sc:run:other"))
    intercept[DecisionRunner.RunFailure](DecisionRunner.run(wrong, config))
    assertEquals(ReviewFiles.all(q).map(Files.readString(_)), before, "a wrong ID replaces nothing")
    val noDir = params(d, None, attempt = 3).copy(replaceReviewQueueOf = Some(first.erRunId))
    intercept[DecisionRunner.RunFailure](DecisionRunner.run(noDir, config))
    val ok = params(d, Some(q), attempt = 4).copy(replaceReviewQueueOf = Some(first.erRunId))
    val second = DecisionRunner.run(ok, config)
    assertNotEquals(second.erRunId, first.erRunId)
    val manifest = ujson.read(Files.readString(q.resolve(ReviewFiles.ManifestFile)))
    assertEquals(manifest("erRunId").str, second.erRunId)
    assertEquals(manifest("replacesErRunId").str, first.erRunId)
    assertEquals(ReviewFiles.existingQueueRunId(q), Right(second.erRunId))
    // Same inputs and seed: the same rows, apart from the run IDs in the mapping file.
    assertEquals(Files.readString(q.resolve(ReviewFiles.QueueFile)), before.head)
    assert(Files.list(q).iterator.asScala.forall(!_.getFileName.toString.endsWith(".tmp")))
  }

  test("the review queue hides decisions, scores, and features; the mapping file keeps them") {
    val q = Files.createTempDirectory("queue")
    val s = DecisionRunner.run(params(runDir(), Some(q)), config)
    val queue = Files.readAllLines(q.resolve(ReviewFiles.QueueFile)).asScala.toVector
    assertEquals(Csv.parseRow(queue.head), ReviewQueue.QueueHeader)
    assertEquals(queue.size, 1 + 5)
    val forbidden = Vector(
      "decision",
      "score",
      "confidence",
      "feature",
      "rule",
      "reason",
      "stratum",
      "path",
      "policy",
      "eligible"
    )
    assert(
      ReviewQueue.QueueHeader.forall(h => !forbidden.exists(h.contains)),
      ReviewQueue.QueueHeader.toString
    )
    val text = queue.mkString("\n")
    Vector(
      "ACCEPTED",
      "REJECTED",
      "UNRESOLVED",
      "CONFLICT",
      "PROBABILISTIC",
      "EXACT_ID",
      "er-v1",
      "jaro"
    ).foreach { t =>
      assert(!text.contains(t), s"queue leaks '$t'")
    }
    val rows = queue.tail.map(Csv.parseRow)
    assert(rows.forall(_.size == ReviewQueue.QueueHeader.size))
    val byPair = rows.map(r => r(1) -> ReviewQueue.QueueHeader.zip(r).toMap).toMap
    val researcher = byPair.values.find(r => Set(r("left_id"), r("right_id")) == Set(m2, m3)).get
    val (s2, s3) = if researcher("left_id") == m2 then ("left", "right") else ("right", "left")
    assertEquals(
      (researcher(s"${s2}_name"), researcher(s"${s3}_name")),
      ("Wei Zhang", "Wei Zhang 0002")
    )
    assertEquals(researcher(s"${s3}_coauthors_or_authors"), "Bo Chen")
    assertEquals(
      researcher(s"${s3}_title"),
      "'=Gamma, \"quoted\"",
      "formula guard on the parsed cell"
    )
    assertEquals(researcher(s"${s3}_author_position"), "2 of 2")
    assertEquals(researcher(s"${s2}_venue"), "")
    val first = byPair.values.find(r => Set(r("left_id"), r("right_id")) == Set(m1, m2)).get
    assertEquals(
      if first("left_id") == m1 then first("left_venue") else first("right_venue"),
      "Test Conference"
    )
    val w = byPair.values.find(_("left_id") == "CROSSREF:10.5555/t.1").get
    assertEquals(
      (w("left_dataset"), w("right_dataset"), w("right_source_record_id")),
      ("CROSSREF", "DBLP", "conf/t/T1")
    )
    assert(rows.forall(r => r(ReviewQueue.QueueHeader.indexOf("left_record_found")) == "yes"))
    val mapping =
      Files.readAllLines(q.resolve(ReviewFiles.MappingFile)).asScala.toVector.map(Csv.parseRow)
    assertEquals(mapping.head, ReviewQueue.MappingHeader)
    assertEquals(mapping.tail.map(_(1)).toSet, byPair.keySet)
    val mrow =
      mapping.tail
        .map(r => ReviewQueue.MappingHeader.zip(r).toMap)
        .find(r => Set(r("source_id"), r("target_id")) == Set(m2, m3))
        .get
    assertEquals(
      (mrow("match_path"), mrow("decision"), mrow("llm_eligible")),
      ("PROBABILISTIC", "UNRESOLVED", "true")
    )
    assert(mrow("features_json").contains("name_jaro_winkler"))
    assertEquals((mrow("policy_version"), mrow("scoring_rules_version")), ("er-v1", "er-rules-2"))
    val manifest = ujson.read(Files.readString(q.resolve(ReviewFiles.ManifestFile)))
    assertEquals(manifest("scoringRulesVersion").str, "er-rules-2")
    assert(manifest("replacesErRunId").isNull)
    assertEquals((manifest("seed").str, manifest("rows").num), ("7", 5.0))
    assertEquals(s.reviewQueue.get.recordsNotFound, 0)
  }

  test("the review queue is deterministic for a seed") {
    def queue(seed: Long) =
      val q = Files.createTempDirectory("queue")
      DecisionRunner.run(params(runDir(), Some(q)).copy(reviewSeed = seed, reviewSize = 3), config)
      Files.readString(q.resolve(ReviewFiles.QueueFile))
    assertEquals(queue(11L), queue(11L))
  }

  test("command line: required options and an ISO instant") {
    assert(DecisionRunner.parseArgs(Seq("--run-dir", "x")).isLeft)
    assert(
      DecisionRunner
        .parseArgs(
          Seq(
            "--run-dir",
            "x",
            "--code-version",
            "c",
            "--attempt",
            "1",
            "--decided-at",
            "yesterday"
          )
        )
        .isLeft
    )
    val p = DecisionRunner
      .parseArgs(
        Seq(
          "--run-dir",
          "x",
          "--code-version",
          "c",
          "--attempt",
          "2",
          "--decided-at",
          "2026-11-16T00:00:00Z"
        )
      )
      .toOption
      .get
    assertEquals(
      (p.attempt, p.reviewSize, p.reviewSeed, p.reviewQueueDir),
      (2, 300, 20261115L, None)
    )
    assert(DecisionRunner.parseArgs(Seq("--bogus", "1")).isLeft)
  }

  test("the output root must be under target") {
    val p = params(runDir(), None).copy(outRoot = Files.createTempDirectory("not-build-output"))
    intercept[DecisionRunner.RunFailure](DecisionRunner.run(p, config))
  }
