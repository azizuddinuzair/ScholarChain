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
