package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.io.{DataOutputBuffer, Text}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.entityresolution.blocking.{
  BlockingKeys,
  ResearcherBlockingInput,
  WorkBlockingInput
}
import scholarchain.entityresolution.features.MatchFeatures
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.teams.{PairKeys, WorkIdGroupingComparator, WorkIdPartitioner}

/** Key functions used by the jobs: blocking keys and features come from `entityResolution` (never
  * reimplemented here), partitioners are stable, and J08's secondary-sort keys group by work.
  */
class KeysAndPartitionsSuite extends munit.FunSuite:
  private val policy = TestSupport.taskSettings().policy
  private val snapshot = "2026-11-01"

  private def work(key: String, names: Vector[String], doi: Option[String]): WorkRecord =
    WorkRecord(
      SchemaVersions.Work,
      doi.map("doi:" + _).getOrElse(s"dblp:$key"),
      SourceType.DBLP,
      key,
      "Bounded Blocking of Common Names",
      "bounded blocking of common names",
      Some(2020),
      Some("dblp-venue:conf/tst"),
      doi,
      None,
      Some("inproceedings"),
      names.zipWithIndex.map((n, i) =>
        AuthorMention(
          MentionId.of(SourceType.DBLP, key, i),
          i,
          n,
          n.toLowerCase(java.util.Locale.ROOT),
          None,
          None,
          None
        )
      ),
      Vector.empty,
      None,
      Provenance(
        Vector(SourceRef(SourceType.DBLP, key, snapshot)),
        TestSupport.runId,
        Some("er-v1"),
        None,
        None,
        SchemaVersions.Work
      )
    )

  test("entity keys are exactly the entityResolution BlockingKeys results") {
    val w = work("conf/tst/WangZ20", Vector("Wei Wang", "Li Zhang 0002"), Some("10.5555/x.1"))
    val (workRef, mentions) = EntityRefs.fromWork(w, 100)
    assertEquals(
      workRef.keys(policy),
      BlockingKeys.work(WorkBlockingInput(w.title, w.year, w.venueId, w.doi, None, None), policy)
    )
    assertEquals(
      mentions.head.keys(policy),
      BlockingKeys.researcher(
        ResearcherBlockingInput("Wei Wang", Vector("Wei Wang", "Li Zhang 0002"), None, None, None),
        policy
      )
    )
    assertEquals(mentions.head.keys(policy).primary.map(_.render), Some("er-v1/RN/wang|w"))
    assertEquals(workRef.keys(policy).exactIdKeys.map(_.render), Vector("er-v1/WD/doi:10.5555/x.1"))
  }

  test("mentions on giant teams carry no coauthor names into features (missing, not zero)") {
    val names = (0 until 5).toVector.map(i => s"Author Number$i")
    val (_, small) = EntityRefs.fromWork(work("conf/tst/Five", names, None), 5)
    val (_, giant) = EntityRefs.fromWork(work("conf/tst/Five", names, None), 4)
    assertEquals(small.head.researcher.get.coauthorRawNames, names)
    assertEquals(giant.head.researcher.get.coauthorRawNames, Vector.empty)
    val f = MatchFeatures.researcher(
      giant(0).researcherFeatureInput.get,
      giant(1).researcherFeatureInput.get
    )
    assert(!f.toFeatureMap.contains("coauthor_jaccard"))
    // Repair 04 (E1 fixed in step 2; review m2): the shared count is absent too, never 0.0.
    assert(!f.toFeatureMap.contains("shared_coauthor_count"))
  }

  test("hadoop sources parse ORCID and OpenAlex work IDs only through Identifiers (review m5)") {
    val src = TestSupport.repoRoot.resolve(
      "modules/hadoop/src/main/scala/scholarchain/hadoop/sources/SourceNormalizers.scala"
    )
    val t = Files.readString(src)
    assert(!t.contains("orcid\\\\.org"), "local ORCID URL regex")
    assert(t.contains("Identifiers.orcid("))
    assert(t.contains("Identifiers.openAlexWork"))
  }

  test(
    "candidates: mention pairs are canonical; work candidates target the other record's work ID"
  ) {
    val a = work("conf/tst/A", Vector("Wei Wang", "Li Zhang"), Some("10.5555/x.1"))
    val b = a.copy(
      sourceRecordId = "conf/tst/B",
      workId = "dblp:conf/tst/B",
      doi = None,
      provenance =
        a.provenance.copy(sources = Vector(SourceRef(SourceType.DBLP, "conf/tst/B", snapshot)))
    )
    val (ra, ma) = EntityRefs.fromWork(a, 100)
    val (rb, _) = EntityRefs.fromWork(b, 100)
    val key = workRefKey(ra)
    val wc = Candidates.build(rb, ra, key, TestSupport.runId, "er-v1").toOption.get.candidate
    assertEquals(wc.entityKind, MatchEntityKind.WORK)
    assertEquals(wc.sourceKind, MatchRefKind.SOURCE_RECORD)
    assertEquals(wc.sourceId, "DBLP:conf/tst/A")
    assertEquals(wc.targetId, "dblp:conf/tst/B")
    assertEquals(
      wc.features,
      MatchFeatures.work(ra.workFeatureInput.get, rb.workFeatureInput.get).toFeatureMap
    )
    val mc = Candidates
      .build(ma(1), ma(0), mentionKey(ma(0)), TestSupport.runId, "er-v1")
      .toOption
      .get
      .candidate
    assert(mc.sourceId < mc.targetId)
    assertEquals((mc.sourceKind, mc.targetKind), (MatchRefKind.MENTION, MatchRefKind.MENTION))
    assertEquals(mc.provenance.sources, Vector(SourceRef(SourceType.DBLP, "conf/tst/A", snapshot)))
  }

  // Phase 5 Session B (match-candidate-v4, finding D1-new): the score is None when its primary
  // feature is absent, never a 0.0 that looks like a measured dissimilarity; the feature set
  // version has its own field and provenance names no model.
  test("candidates: score is None when the primary feature is absent, else that feature (v4)") {
    val a = work("conf/tst/A", Vector("Wei Wang", "Li Zhang"), None)
    val b = a.copy(
      sourceRecordId = "conf/tst/B",
      workId = "dblp:conf/tst/B",
      provenance =
        a.provenance.copy(sources = Vector(SourceRef(SourceType.DBLP, "conf/tst/B", snapshot)))
    )
    val (ra, ma) = EntityRefs.fromWork(a, 100)
    val (rb, _) = EntityRefs.fromWork(b, 100)
    val key = workRefKey(ra)
    val present = Candidates.build(ra, rb, key, TestSupport.runId, "er-v1").toOption.get.candidate
    assertEquals(present.featureSetVersion, MatchFeatures.FeatureSetVersion)
    assertEquals(present.provenance.modelVersion, None)
    assertEquals(present.score, present.features.get("title_jaro_winkler"))
    assertEquals(present.score, Some(1.0))
    // A title of punctuation only normalizes to empty: title_jaro_winkler is absent.
    val noTitle = rb.copy(work = rb.work.map(_.copy(title = "?!?")))
    val absent =
      Candidates.build(ra, noTitle, key, TestSupport.runId, "er-v1").toOption.get.candidate
    assert(!absent.features.contains("title_jaro_winkler"), absent.features.toString)
    assertEquals(absent.score, None)
    assert(
      Candidates
        .build(ra, noTitle, key, TestSupport.runId, "er-v1")
        .toOption
        .get
        .json
        .contains("\"score\":null")
    )
    // Researchers: a name of punctuation only has no name_jaro_winkler, so no score.
    val noName = ma(1).copy(researcher = ma(1).researcher.map(_.copy(rawName = "?!?")))
    val r = Candidates
      .build(ma(0), noName, mentionKey(ma(0)), TestSupport.runId, "er-v1")
      .toOption
      .get
      .candidate
    assert(!r.features.contains("name_jaro_winkler"), r.features.toString)
    assertEquals(r.score, None)
    val rp = Candidates
      .build(ma(0), ma(1), mentionKey(ma(0)), TestSupport.runId, "er-v1")
      .toOption
      .get
      .candidate
    assert(rp.score.isDefined)
    assertEquals(rp.score, rp.features.get("name_jaro_winkler"))
    assertEquals(Candidates.score(Some(Double.NaN)), None)
    assertEquals(Candidates.score(Some(0.0)), Some(0.0))
  }

  // Phase 4 review H4: the J03 and J05 mapper guard. A key BlockingKey.parse refuses is routed to
  // the reject path (never emitted to a reducer, which would stop on it); readable keys are emitted
  // in order.
  test("J03/J05 mapper guard: refused keys go to rejects, readable keys are emitted (H4)") {
    val good =
      Vector("er-v1/WD/doi:10.5555/a.1", "er-v1/RN/wang|w", "er-v1/RO/orcid:0000-0002-1825-0097")
    val bad = Vector(
      "er-v1/WD/doi:10.5555/uni space",
      "er-v1/RN/wang w",
      "no-slashes",
      "er-v1/ZZ/x",
      "er-v1/WD/"
    )
    val (readable, refused) = ReadableKeys.partition(
      Vector(bad(0), good(0), bad(1), good(1)) ++
        bad.drop(2) :+ good(2)
    )
    assertEquals(readable, good)
    assertEquals(refused.map(_._1), bad)
    refused.foreach((k, problem) => assert(problem.nonEmpty, k))
    assertEquals(ReadableKeys.partition(Vector.empty), (Vector.empty, Vector.empty))
    // The guard agrees with BlockingKey.parse on every key a real record produces.
    val (ra, ms) = EntityRefs.fromWork(
      work("conf/tst/A", Vector("Wei Wang", "Li Zhang"), Some("10.5555/x.1")),
      100
    )
    val keys =
      (ra +: ms).flatMap(r => r.keys(policy).exactIdKeys ++ r.keys(policy).primary).map(_.render)
    assert(keys.nonEmpty)
    assertEquals(ReadableKeys.partition(keys), (keys, Vector.empty))
  }

  private def workRefKey(r: EntityRef) = r.keys(policy).primary.get
  private def mentionKey(r: EntityRef) = r.keys(policy).primary.get

  test("the stable partitioner is FNV-1a based, in range, and independent of the JVM") {
    assertEquals(StableKeyPartitioner.fnv1a32(Array.emptyByteArray, 0), 0x811c9dc5)
    // FNV-1a 32-bit test vector: "a" -> 0xe40c292c.
    assertEquals(StableKeyPartitioner.fnv1a32("a".getBytes(StandardCharsets.UTF_8), 1), 0xe40c292c)
    val p = new StableKeyPartitioner
    (1 to 2000).foreach { i =>
      val k = new Text(s"key-$i")
      val part = p.getPartition(k, new Text(), 7)
      assert(part >= 0 && part < 7)
      assertEquals(part, StableKeyPartitioner.partition(s"key-$i", 7))
    }
    assertEquals(p.getPartition(new Text("x"), new Text(), 1), 0)
  }

  test("J08 keys sort numerically by position pair and partition and group by work ID only") {
    assertEquals(PairKeys.key("doi:10.1/a", 2, 10), "doi:10.1/a\t0000002\t0000010")
    assert(PairKeys.key("w", 2, 10) > PairKeys.key("w", 2, 9))
    val part = new WorkIdPartitioner
    val g = new WorkIdGroupingComparator
    val k1 = new Text(PairKeys.key("doi:10.1/a", 0, 1))
    val k2 = new Text(PairKeys.key("doi:10.1/a", 5, 9))
    val k3 = new Text(PairKeys.key("doi:10.1/a-b", 0, 1))
    assertEquals(part.getPartition(k1, new Text(), 5), part.getPartition(k2, new Text(), 5))
    assertEquals(
      part.getPartition(k1, new Text(), 5),
      StableKeyPartitioner.partition("doi:10.1/a", 5)
    )
    assertEquals(g.compare(k1, k2), 0)
    assert(g.compare(k1, k3) != 0)
    def ser(t: Text) =
      val b = new DataOutputBuffer()
      t.write(b)
      b.getData.take(b.getLength)
    val (b1, b2, b3) = (ser(k1), ser(k2), ser(k3))
    assertEquals(g.compare(b1, 0, b1.length, b2, 0, b2.length), 0)
    assert(g.compare(b1, 0, b1.length, b3, 0, b3.length) != 0)
  }

  test("hadoop sources never reimplement blocking keys or match features (law 9)") {
    val root = TestSupport.repoRoot.resolve("modules/hadoop/src/main/scala")
    val files = Files.walk(root).iterator.asScala.filter(_.toString.endsWith(".scala")).toVector
    val text = files.map(f => f -> Files.readString(f)).toMap
    val forbidden = Vector(
      "java.text.Normalizer",
      "jaroWinkler",
      "def nameKey",
      "def familyKey",
      "def titleYearValue",
      "def coauthorSegments",
      "def jaccard",
      "StopWords"
    )
    for (f, t) <- text; token <- forbidden do assert(!t.contains(token), s"$f contains $token")
    // Every case conversion names Locale.ROOT.
    val Case = raw"\.(toLowerCase|toUpperCase)\(([^)]*)\)".r
    for (f, t) <- text; m <- Case.findAllMatchIn(t) do
      assert(m.group(2).contains("Locale.ROOT"), s"$f: ${m.matched}")
    // Keys and features are obtained from entityResolution.
    val all = text.values.mkString("\n")
    Vector(
      "BlockingKeys.researcher",
      "BlockingKeys.work",
      "BlockSplitter.plan",
      "BlockSplitter.candidatePairs",
      "MatchFeatures.researcher",
      "MatchFeatures.work"
    )
      .foreach(call => assert(all.contains(call), call))
  }

  test("hadoop depends on no AWS, Spark, or LLM client package") {
    val root = TestSupport.repoRoot.resolve("modules/hadoop/src/main/scala")
    val files = Files.walk(root).iterator.asScala.filter(_.toString.endsWith(".scala")).toVector
    files.foreach { f =>
      val t = Files.readString(f)
      Vector("software.amazon", "com.amazonaws", "org.apache.spark", "openai", "anthropic").foreach(
        p => assert(!t.contains(p), s"$f mentions $p")
      )
    }
  }
