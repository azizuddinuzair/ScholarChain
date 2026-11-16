package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.titles.Titles
import scholarchain.hadoop.TestSupport

/** DBLP parsing and WorkRecord extraction: entities from the committed DTD, multiline titles,
  * Unicode, missing optional fields, repeated authors, and every reject reason.
  */
class DblpExtractSuite extends munit.FunSuite:
  private lazy val entities = DtdEntities.load(Files.readAllBytes(TestSupport.dtd))
  private lazy val parser = new DblpRecordParser(entities)
  private val ctx = ExtractContext(
    "J01-dblp-extract",
    TestSupport.runId,
    "2026-11-01",
    TestSupport.retainedTypes.toSet,
    "er-v1"
  )

  /** Records of a fixture, split on top-level start tags by the record reader logic. */
  private def records(name: String, encoding: String): Vector[DblpRecordWritable] =
    val text =
      new String(Files.readAllBytes(TestSupport.fixture(name)), StandardCharsets.ISO_8859_1)
    val starts =
      "<(article|inproceedings|proceedings|book|incollection|phdthesis|mastersthesis|www|person|data)[ >]".r
        .findAllMatchIn(text)
        .map(_.start)
        .toVector
    starts.zipWithIndex.map { (s, i) =>
      val tpe = text.substring(s + 1).takeWhile(_.isLetter)
      val endTag = s"</$tpe>"
      val end = text.indexOf(endTag, s)
      val (body, truncated) =
        if end < 0 || starts.lift(i + 1).exists(_ < end) then
          (text.substring(s, starts.lift(i + 1).getOrElse(text.length)), true)
        else (text.substring(s, end + endTag.length), false)
      val bytes = body.getBytes(StandardCharsets.ISO_8859_1)
      new DblpRecordWritable(
        s.toLong,
        name,
        encoding,
        tpe,
        truncated,
        false,
        bytes.length.toLong,
        bytes
      )
    }

  private def outcomes =
    records("dblp/mini.xml", "ISO-8859-1").map(r => DblpExtract.extract(r, parser, ctx))

  private def accepted(key: String): WorkRecord =
    outcomes.collectFirst {
      case ExtractOutcome.Accepted(w, _, _, _) if w.sourceRecordId == key => w
    }.get

  private def rejected: Vector[RejectRecord] = outcomes.collect {
    case ExtractOutcome.Rejected(r, _, _) => r
  }

  test("the committed DTD declares the character entities used by DBLP") {
    assertEquals(entities.get("eacute"), Some("é"))
    assertEquals(entities.get("uuml"), Some("ü"))
    assertEquals(entities.get("reg"), Some("®"))
    assert(entities.size >= 60, entities.size.toString)
    assert(!entities.keys.exists(_.startsWith("%")), "parameter entities are not general entities")
  }

  test("an article with an entity, an ORCID, a multiline title with markup, and a DOI") {
    val w = accepted("journals/tst/AlphaGD20")
    assertEquals(w.workId, "doi:10.5555/test.0001")
    assertEquals(w.doi, Some("10.5555/test.0001"))
    assertEquals(w.title, "A Study of Multiline Titles.")
    assertEquals(w.normalizedTitle, Titles.normalize("A Study of Multiline Titles."))
    assertEquals(w.year, Some(2020))
    assertEquals(w.venueId, Some("dblp-venue:journals/tst"))
    assertEquals(w.publicationType, Some("article"))
    assertEquals(w.authors.map(_.rawName), Vector("José Alpha", "Beta Gamma 0001", "Carla Delta"))
    assertEquals(
      w.authors.map(_.normalizedName),
      w.authors.map(a => Names.normalizedName(a.rawName))
    )
    assertEquals(w.authors.head.orcid, Some("0000-0002-1825-0097"))
    assertEquals(
      w.authors.map(_.mentionId),
      (0 until 3).toVector.map(MentionId.of(SourceType.DBLP, w.sourceRecordId, _))
    )
    assertEquals(
      w.provenance.sources,
      Vector(SourceRef(SourceType.DBLP, "journals/tst/AlphaGD20", "2026-11-01"))
    )
    assertEquals(w.provenance.runId, TestSupport.runId)
    assert(Wire.encode(w).isRight)
  }

  test("repeated authors stay distinct mentions; an ORCID with a bad check character is dropped") {
    val out = outcomes.collectFirst {
      case a @ ExtractOutcome.Accepted(w, _, _, _) if w.sourceRecordId == "conf/tst/WangWZ22" => a
    }.get
    val w = out.work
    assertEquals(w.workId, "arxiv:2201.00001")
    assertEquals(w.arxivId, Some("2201.00001"))
    assertEquals(w.authors.map(_.rawName), Vector("Wei Wang", "Wei Wang", "Li Zhang"))
    assertEquals(w.authors.map(_.mentionId).distinct.size, 3)
    assertEquals(w.authors(2).orcid, None)
    assertEquals(out.notes, Vector("INVALID_MENTION_ORCID_DROPPED"))
  }

  test("missing optional fields: no ee gives a dblp work ID; no authors is still a work") {
    val solo = accepted("conf/tst/Solo21")
    assertEquals(solo.workId, "dblp:conf/tst/Solo21")
    assertEquals(solo.doi, None)
    assertEquals(solo.venueId, Some("dblp-venue:conf/tst"))
    val none = accepted("reference/tst/NoAuthors14")
    assertEquals(none.authors, Vector.empty)
    assertEquals(none.publicationType, Some("incollection"))
  }

  test("titles with sub and sup markup keep their text") {
    assertEquals(accepted("journals/tst/Team23").title, "A Five Author Team: Sub2 and Sup3.")
  }

  test("every reject has its reason, key, input, offset, and a bounded excerpt") {
    val byKey = rejected.map(r => r.sourceRecordKey.getOrElse("-") -> r.reasonCode).toMap
    assertEquals(byKey("homepages/00/0000"), RejectReason.UNSUPPORTED_RECORD_TYPE)
    assertEquals(byKey("conf/tst/2021"), RejectReason.UNSUPPORTED_RECORD_TYPE)
    assertEquals(byKey("journals/tst/BadYear"), RejectReason.INVALID_YEAR)
    assertEquals(byKey("journals/tst/NoTitle"), RejectReason.MISSING_REQUIRED_FIELD)
    assertEquals(byKey("journals/tst/BadEntity"), RejectReason.MALFORMED_XML)
    assertEquals(byKey("journals/tst/Trunc24"), RejectReason.MALFORMED_XML)
    val trunc = rejected.find(_.sourceRecordKey.contains("journals/tst/Trunc24")).get
    assert(trunc.detail.startsWith("truncated record"), trunc.detail)
    rejected.foreach { r =>
      assertEquals(r.inputName, Some("dblp/mini.xml"))
      assert(r.byteOffset.exists(_ >= 0))
      assert(r.excerpt.forall(_.length <= RejectRecord.MaxExcerptLength))
      assert(r.rawHash.isDefined)
      assertEquals(r.runId, TestSupport.runId)
      assertEquals(r.snapshot, "2026-11-01")
      assert(Wire.encode(r).isRight)
    }
    val bad = rejected.find(_.sourceRecordKey.contains("journals/tst/BadEntity")).get
    assert(bad.detail.contains("bogus"), bad.detail)
  }

  test("Unicode: UTF-8 names and titles, ligatures, and entities mixed with direct characters") {
    val outs =
      records("dblp/unicode-utf8.xml", "UTF-8").map(r => DblpExtract.extract(r, parser, ctx))
    val works = outs.collect { case ExtractOutcome.Accepted(w, _, _, _) => w }
    assertEquals(works.size, 2)
    assertEquals(works.head.authors.map(_.rawName), Vector("Zoë Łukasiewicz", "王伟", "Ψυχή Ἀθηνᾶ"))
    assertEquals(works.head.title, "Ünïcödé Títles & Ligatures: ﬁne.")
    assertEquals(works.head.normalizedTitle, Titles.normalize("Ünïcödé Títles & Ligatures: ﬁne."))
    works.head.authors.foreach(a => assert(a.normalizedName.nonEmpty, a.rawName))
    assertEquals(works(1).authors.map(_.rawName), Vector("Müller Schröder"))
    assertEquals(works(1).title, "Entity & direct ü together.")
  }

  test("bytes invalid in the declared encoding are an ENCODING_ERROR reject") {
    val bytes = "<article key=\"journals/x/Bad\"><title>caf".getBytes(StandardCharsets.US_ASCII) ++
      Array(0xc3.toByte, 0x28.toByte) ++ "</title></article>".getBytes(StandardCharsets.US_ASCII)
    val rec = new DblpRecordWritable(
      0L,
      "x.xml",
      "UTF-8",
      "article",
      false,
      false,
      bytes.length.toLong,
      bytes
    )
    DblpExtract.extract(rec, parser, ctx) match
      case ExtractOutcome.Rejected(r, _, _) =>
        assertEquals(r.reasonCode, RejectReason.ENCODING_ERROR)
        assertEquals(r.sourceRecordKey, Some("journals/x/Bad"))
      case other => fail(s"expected a reject, got $other")
  }

  test("a record flagged too large is a RECORD_TOO_LARGE reject") {
    val bytes = "<article key=\"journals/x/Big\"><title>Big".getBytes(StandardCharsets.US_ASCII)
    val rec =
      new DblpRecordWritable(10L, "x.xml", "UTF-8", "article", false, true, 99999999L, bytes)
    DblpExtract.extract(rec, parser, ctx) match
      case ExtractOutcome.Rejected(r, _, _) =>
        assertEquals(r.reasonCode, RejectReason.RECORD_TOO_LARGE)
      case other => fail(s"expected a reject, got $other")
  }

  test("a DOCTYPE inside a record is refused (no external entities)") {
    val text =
      """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/hostname">]><article key="a/b"><title>&e;</title></article>"""
    assert(parser.parse(text).isLeft)
  }

  test("venue IDs come from the DBLP key prefix") {
    assertEquals(DblpExtract.venueId("conf/acllaw/HanaRSS10"), Some("dblp-venue:conf/acllaw"))
    assertEquals(
      DblpExtract.venueId("journals/corr/abs-2101-00001"),
      Some("dblp-venue:journals/corr")
    )
    assertEquals(DblpExtract.venueId("single"), None)
    assertEquals(DblpVenues.venueType("dblp-venue:journals/tods"), "journal")
    assertEquals(DblpVenues.venueType("dblp-venue:conf/sigmod"), "conference")
  }

  // Phase 5 Session B (Phase 4 review Q1): a record nested deeper than NestingLimits.MaxDepth is a
  // MALFORMED_XML reject, never a crash; a record at the limit is read.
  test("DBLP records nested deeper than the limit are MALFORMED_XML rejects (Q1)") {
    val max = scholarchain.hadoop.common.NestingLimits.MaxDepth
    // The record is level 1 and <title> level 2, so the title holds max - 2 nested <i> elements.
    def record(levels: Int) =
      "<article key=\"journals/q1/Deep20\"><author>Ann Lee</author><title>" +
        "<i>" * (levels - 2) + "Deep" + "</i>" * (levels - 2) + "</title><year>2020</year></article>"
    def outcome(levels: Int) =
      val bytes = record(levels).getBytes(StandardCharsets.UTF_8)
      DblpExtract.extract(
        new DblpRecordWritable(
          0L,
          "q1.xml",
          "UTF-8",
          "article",
          false,
          false,
          bytes.length.toLong,
          bytes
        ),
        parser,
        ctx
      )
    outcome(max) match
      case ExtractOutcome.Accepted(w, _, _, _) => assertEquals(w.title, "Deep")
      case other                               => fail(s"expected acceptance at the limit: $other")
    for levels <- Vector(max + 1, 100000) do
      outcome(levels) match
        case ExtractOutcome.Rejected(r, _, _) =>
          assertEquals(r.reasonCode, RejectReason.MALFORMED_XML, s"$levels levels")
          assert(r.detail.contains("nesting depth"), r.detail)
        case other => fail(s"expected a reject at $levels levels: $other")
  }
