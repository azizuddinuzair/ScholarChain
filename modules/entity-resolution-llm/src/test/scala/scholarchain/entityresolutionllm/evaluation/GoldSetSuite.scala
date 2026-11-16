package scholarchain.entityresolutionllm.evaluation

/** Gold-label validation and the dev/test split, on synthetic rows only (no gold material). */
class GoldSetSuite extends munit.FunSuite:

  private def id(c: Char) = "er-pair:" + c.toString * 64
  private val a = id('a')
  private val b = id('b')
  private val c = id('c')
  private val queue = Set(a, b, c)

  private def csv(rows: String*) =
    ("candidate_pair_id,label,notes" +: rows).mkString("\r\n") + "\r\n"

  test("valid file: CRLF, case-insensitive trimmed labels, quoted notes") {
    val r =
      GoldSet.validate(csv(s"$a,MATCH,x", s"$b, non_match ,\"y, z\"", s"$c,Unsure,"), queue, 3)
    assertEquals(
      r,
      Right(
        Vector(
          GoldRow(a, GoldLabel.MATCH, "x"),
          GoldRow(b, GoldLabel.NON_MATCH, "y, z"),
          GoldRow(c, GoldLabel.UNSURE, "")
        )
      )
    )
  }

  test("each failure is reported with its row") {
    val other = id('d')
    val r = GoldSet.validate(
      csv(s"$a,MATCH,", s"$a,MATCH,", s"$other,MATCH,", s"$b,maybe,", "nope,MATCH,", s"$c,MATCH"),
      queue,
      3
    )
    val es = r.left.toOption.get
    assert(es.exists(_.contains("6 data rows, expected 3")), es)
    assert(
      es.exists(e => e.startsWith("row 2:") && e.contains("duplicates row 1")),
      es
    )
    assert(es.exists(e => e.startsWith("row 3:") && e.contains("not in review-queue.csv")), es)
    assert(es.exists(e => e.startsWith("row 4:") && e.contains("'maybe'")), es)
    assert(es.exists(e => e.startsWith("row 5:") && e.contains("not a candidate pair ID")), es)
    assert(es.exists(e => e.startsWith("row 6:") && e.contains("2 cells")), es)
  }

  test("wrong header is refused") {
    val r = GoldSet.validate(s"id,label,notes\n$a,MATCH,\n", queue, 1)
    assert(r.left.toOption.get.exists(_.startsWith("header is")), r)
  }

  test("unbalanced quote is refused") {
    assert(GoldSet.validate(csv(s"$a,MATCH,\"open"), queue, 1).isLeft)
  }

  test("split: stable SHA-256 of seed and ID, stratified 50/50 per kind, order-independent") {
    val pairs =
      (0 until 10).map(i => (f"er-pair:${i}%064x", if i < 6 then "RESEARCHER" else "WORK"))
    val s1 = Split.assign("20261116", pairs)
    val s2 = Split.assign("20261116", pairs.reverse)
    assertEquals(s1, s2)
    assertEquals(s1.count(x => x.entityKind == "RESEARCHER" && x.split == "dev"), 3)
    assertEquals(s1.count(x => x.entityKind == "WORK" && x.split == "dev"), 2)
    s1.foreach(x => assertEquals(x.hash, Split.hash("20261116", x.pairId)))
    // Within a kind the dev pairs are exactly those with the smallest hashes.
    s1.groupBy(_.entityKind).values.foreach { v =>
      val maxDev = v.filter(_.split == "dev").map(_.hash).max
      assert(v.filter(_.split == "test").forall(_.hash > maxDev))
    }
    def devIds(s: Seq[Split.Assignment]) = s.filter(_.split == "dev").map(_.pairId).toSet
    assertNotEquals(devIds(Split.assign("1", pairs)), devIds(s1), "the seed changes the split")
  }

  test("split hash is SHA-256 of \"<seed>:<id>\"") {
    // sha256("1:x") computed independently.
    assertEquals(
      Split.hash("1", "x"),
      java.security.MessageDigest
        .getInstance("SHA-256")
        .digest("1:x".getBytes("UTF-8"))
        .map(b => f"${b & 0xff}%02x")
        .mkString
    )
  }

  test("split file round trip") {
    val s = Split.assign("7", Vector((a, "WORK"), (b, "WORK"), (c, "RESEARCHER")))
    assertEquals(Split.parse(Split.render(s)), Right(s))
    assert(Split.parse("x\n").isLeft)
  }

  test("fenced block after a heading") {
    val md = "# T\n\n## Instruction\n\n```text\nline 1\nline 2\n```\n\n## Other\n```json\n{}\n```\n"
    assertEquals(
      GoldEvaluation.fencedBlockAfter(md, "## Instruction", "text"),
      Some("line 1\nline 2")
    )
    assertEquals(GoldEvaluation.fencedBlockAfter(md, "## Missing", "text"), None)
  }
