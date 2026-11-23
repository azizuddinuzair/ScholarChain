package scholarchain.hadoop.teams

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.hadoop.TestSupport

class PairExpansionSuite extends munit.FunSuite:
  private val snapshot = "2026-11-01"

  private def team(key: String, n: Int, year: Option[Int] = Some(2020)): MentionTeam =
    MentionTeam(
      SchemaVersions.MentionTeam,
      s"dblp:$key",
      year,
      (0 until n).toVector.map(i => MentionId.of(SourceType.DBLP, key, i)),
      n,
      Provenance(
        Vector(SourceRef(SourceType.DBLP, key, snapshot)),
        TestSupport.runId,
        Some("er-v1"),
        None,
        None,
        SchemaVersions.MentionTeam
      )
    )

  private def positions(t: MentionTeam): Set[(Int, Int)] =
    PairExpansion
      .pairs(t)
      .map(p => (math.min(p.positionA, p.positionB), math.max(p.positionA, p.positionB)))
      .toSet

  test("pair count is n * (n - 1) / 2") {
    assertEquals(
      (0 to 6).map(n => PairExpansion.pairCount(n.toLong)).toVector,
      Vector(0L, 0L, 1L, 3L, 6L, 10L, 15L)
    )
    assertEquals(PairExpansion.pairCount(1000L), 499500L)
  }

  test("a single-author paper yields no pairs") {
    assertEquals(PairExpansion.pairs(team("conf/x/A1", 1)).toVector, Vector.empty)
  }

  test("a two-author paper yields exactly one pair, with both positions") {
    val t = team("conf/x/AB2", 2)
    val ps = PairExpansion.pairs(t).toVector
    assertEquals(ps.size, 1)
    val p = ps.head
    assertEquals(Set(p.positionA, p.positionB), Set(0, 1))
    assert(p.mentionA < p.mentionB)
    assertEquals(p.mentionA, t.mentionIds(p.positionA))
    assertEquals(p.mentionB, t.mentionIds(p.positionB))
    assertEquals(p.workId, "dblp:conf/x/AB2")
    assertEquals(p.year, Some(2020))
    assertEquals(p.teamSize, 2)
    assertEquals(p.provenance.sources, t.provenance.sources)
    assertEquals(p.provenance.schemaVersion, SchemaVersions.MentionPairCandidate)
  }

  test("a three-author paper yields the three pairs {0,1}, {0,2}, {1,2}") {
    val t = team("conf/x/ABC3", 3)
    assertEquals(positions(t), Set((0, 1), (0, 2), (1, 2)))
    assertEquals(PairExpansion.pairs(t).size, 3)
  }

  test("a five-author paper yields ten distinct canonical pairs that pass core validation") {
    val t = team("journals/x/Five5", 5, None)
    val ps = PairExpansion.pairs(t).toVector
    assertEquals(ps.size, 10)
    assertEquals(positions(t), (for i <- 0 until 5; j <- i + 1 until 5 yield (i, j)).toSet)
    ps.foreach { p =>
      assert(p.mentionA < p.mentionB, "canonical order")
      assertEquals(p.year, None)
      assert(Wire.encode(p).isRight, Wire.encode(p).left.map(_.map(_.message)).toString)
    }
  }

  test("a 120-author team expands lazily into 7140 distinct pairs") {
    val t = team("journals/x/Big", 120)
    var count = 0
    val seen = scala.collection.mutable.HashSet.empty[(String, String)]
    PairExpansion.pairs(t).foreach { p =>
      count += 1
      seen += ((p.mentionA, p.mentionB))
    }
    assertEquals(count, 7140)
    assertEquals(seen.size, 7140)
  }

  // D69: chunked (row-major block) expansion of teams above maxPairExpansionPerWork.

  test("pairIndex numbers the pairs of pairs() 0, 1, 2, ... in row-major order") {
    for n <- Vector(2, 3, 5, 17, 120) do
      val t = team(s"journals/x/Idx$n", n)
      val idx = PairExpansion
        .pairs(t)
        .map { p =>
          val (lo, hi) = (math.min(p.positionA, p.positionB), math.max(p.positionA, p.positionB))
          PairExpansion.pairIndex(n.toLong, lo.toLong, hi.toLong)
        }
        .toVector
      assertEquals(idx, (0L until PairExpansion.pairCount(n.toLong)).toVector, s"n=$n")
    intercept[IllegalArgumentException](PairExpansion.pairIndex(5L, 2L, 2L)) // self-pair
    intercept[IllegalArgumentException](PairExpansion.pairIndex(5L, 3L, 1L))
    intercept[IllegalArgumentException](PairExpansion.pairIndex(5L, 0L, 5L))
  }

  test("blocks cover every pair index exactly once, each at most the cap") {
    for n <- Vector(2, 3, 4, 5, 10, 37, 120); cap <- Vector(1L, 2L, 3L, 7L, 100L, 7139L, 7140L) do
      val total = PairExpansion.pairCount(n.toLong)
      val blocks = PairExpansion.blockCount(n.toLong, cap)
      val sizes = (0L until blocks).map(b => PairExpansion.blockSize(n.toLong, cap, b))
      assertEquals(sizes.sum, total, s"n=$n cap=$cap")
      assert(sizes.forall(s => s >= 1 && s <= cap), s"n=$n cap=$cap sizes=$sizes")
      assertEquals(PairExpansion.blockSize(n.toLong, cap, blocks), 0L)
      assertEquals(PairExpansion.blockSize(n.toLong, cap, -1L), 0L)
      // blockOf of every index agrees with blockSize.
      val byBlock = (0L until total).groupBy(PairExpansion.blockOf(_, cap)).view.mapValues(_.size)
      (0L until blocks).foreach(b => assertEquals(byBlock(b).toLong, sizes(b.toInt)))
      assertEquals(PairExpansion.chunked(n.toLong, cap), total > cap)
    assertEquals(PairExpansion.blockCount(5L, 3L), 4L) // 10 pairs: 3 + 3 + 3 + 1
    assertEquals(PairExpansion.blockCount(1L, 3L), 0L)
    intercept[IllegalArgumentException](PairExpansion.blockCount(5L, 0L))
  }

  test("chunk keys group by work ID plus block; plain keys group by work ID as before") {
    def group(k: String): String =
      val b = k.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      new String(
        b,
        0,
        PairKeys.groupLength(b, 0, b.length),
        java.nio.charset.StandardCharsets.UTF_8
      )
    val plain = PairKeys.key("dblp:conf/x/A", 3, 12)
    assertEquals(plain, "dblp:conf/x/A\t0000003\t0000012")
    assertEquals(group(plain), "dblp:conf/x/A")
    assertEquals(PairKeys.parseGroup(plain), ("dblp:conf/x/A", None))
    val chunk = PairKeys.chunkKey("dblp:conf/x/A", 41L, 3, 12)
    assertEquals(chunk, "dblp:conf/x/A\t#41\t0000003\t0000012")
    assertEquals(group(chunk), "dblp:conf/x/A\t#41")
    assertEquals(PairKeys.parseGroup(chunk), ("dblp:conf/x/A", Some(41L)))
    // Different blocks of one work are different groups (so they can go to different reducers).
    assertNotEquals(
      group(PairKeys.chunkKey("w", 0L, 0, 1)),
      group(PairKeys.chunkKey("w", 1L, 0, 4))
    )
    // Plain keys partition exactly as the work-ID-only J07 partitioner (unchanged outputs).
    val p = new PairGroupPartitioner
    val w = new WorkIdPartitioner
    Vector("dblp:a", "doi:10.1/x", "arxiv:2201.00001").foreach { id =>
      val k = new org.apache.hadoop.io.Text(PairKeys.key(id, 1, 2))
      assertEquals(p.getPartition(k, k, 7), w.getPartition(k, k, 7), id)
    }
    // The raw-bytes grouping comparator agrees with group().
    val cmp = new PairGroupingComparator
    def ser(s: String) =
      val bos = new java.io.ByteArrayOutputStream()
      new org.apache.hadoop.io.Text(s).write(new java.io.DataOutputStream(bos))
      bos.toByteArray
    val a = ser(PairKeys.chunkKey("w", 2L, 0, 5))
    val b = ser(PairKeys.chunkKey("w", 2L, 1, 3))
    val c = ser(PairKeys.chunkKey("w", 3L, 1, 4))
    assertEquals(cmp.compare(a, 0, a.length, b, 0, b.length), 0)
    assert(cmp.compare(a, 0, a.length, c, 0, c.length) != 0)
  }

  test("team() rebuilds the ordered team from author-paper records in any order") {
    val w = WorkRecord(
      SchemaVersions.Work,
      "dblp:conf/x/T3",
      SourceType.DBLP,
      "conf/x/T3",
      "Title",
      "title",
      Some(2021),
      None,
      None,
      None,
      Some("inproceedings"),
      (0 until 3).toVector.map(i =>
        AuthorMention(
          MentionId.of(SourceType.DBLP, "conf/x/T3", i),
          i,
          s"Name $i",
          s"name $i",
          None,
          None,
          None
        )
      ),
      Vector.empty,
      None,
      Provenance(
        Vector(SourceRef(SourceType.DBLP, "conf/x/T3", snapshot)),
        TestSupport.runId,
        Some("er-v1"),
        None,
        None,
        SchemaVersions.Work
      )
    )
    val papers = PairExpansion.authorPapers(w)
    papers.foreach(p => assert(Wire.encode(p).isRight))
    val rebuilt = PairExpansion.team(papers.reverse).toOption.get
    assertEquals(rebuilt.mentionIds, w.authors.map(_.mentionId))
    assert(Wire.encode(rebuilt).isRight)
    assert(PairExpansion.team(papers.drop(1)).isLeft, "a missing position is an error")
    assert(PairExpansion.team(Vector.empty).isLeft)
  }
