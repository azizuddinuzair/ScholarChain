package scholarchain.hadoop.sources

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import scholarchain.core.ids.{MentionId, SourceAuthorProfileId, TextHash, WorkTextId}
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.entityresolution.names.Names
import scholarchain.hadoop.TestSupport

/** One normalizer per source: OpenAlex works and authors, Crossref works, ORCID records. */
class SourceNormalizersSuite extends munit.FunSuite:
  private def ctx(ds: SourceType, snapshot: String) =
    NormContext("J02-source-normalize", TestSupport.runId, ds, snapshot, "er-v1")

  private def lines(name: String): Vector[String] =
    Files.readAllLines(TestSupport.fixture(name), StandardCharsets.UTF_8).asScala.toVector

  private val oaCtx = ctx(SourceType.OPENALEX, "2026-10-14")

  // Repair 04, review m5: OpenAlex work IDs and ORCID iDs are parsed by the entityResolution
  // Identifiers functions (which delegate to core), never by local regexes.
  test("OpenAlex work IDs and mention ORCID iDs follow Identifiers.openAlexWork and orcid") {
    def work(id: String, orcid: String) =
      s"""{"id": "$id", "doi": "https://doi.org/10.5555/m5.ids", "title": "Ids",
         |"authorships": [{"raw_author_name": "Ann Lee", "author": {"orcid": "$orcid"}}]}""".stripMargin
        .replace("\n", " ")
    val ok = OpenAlexWorks
      .normalize(work("https://openalex.org/w77", "orcid.org/0000-0002-1825-0097"), oaCtx)
      .toOption
      .get
      .works
      .head
      ._1
    // Identifiers.openAlexWork uppercases the W (core WorkId.of).
    assertEquals(ok.sourceRecordId, "W77")
    // Identifiers.orcid accepts the scheme-less orcid.org/ form; the mention keeps the bare iD.
    assertEquals(ok.authors.head.orcid, Some("0000-0002-1825-0097"))
    assertEquals(
      ok.authors.head.orcid.map("orcid:" + _),
      scholarchain.entityresolution.ids.Identifiers.orcid("orcid.org/0000-0002-1825-0097").toOption
    )
    // A work ID that is not an OpenAlex work ID is an INVALID_IDENTIFIER reject, even with a DOI.
    val bad =
      OpenAlexWorks.normalize(work("https://openalex.org/X77", "0000-0002-1825-0097"), oaCtx)
    assertEquals(bad.left.toOption.map(_.reason), Some(RejectReason.INVALID_IDENTIFIER))
    // A bad check character is still dropped and noted.
    val badOrcid = OpenAlexWorks
      .normalize(work("W78", "https://orcid.org/0000-0002-1825-0098"), oaCtx)
      .toOption
      .get
    assertEquals(badOrcid.works.head._1.authors.head.orcid, None)
    assertEquals(badOrcid.notes, Vector("INVALID_MENTION_ORCID_DROPPED"))
  }

  test("OpenAlex work: IDs, authors with ORCID and affiliation, topics chain, abstract text") {
    val n = OpenAlexWorks.normalize(lines("sources/openalex-works.jsonl").head, oaCtx).toOption.get
    val (w, json) = n.works.head
    assertEquals(w.workId, "doi:10.5555/test.0001")
    assertEquals(w.sourceRecordId, "W100")
    assertEquals(w.source, SourceType.OPENALEX)
    assertEquals(w.venueId, Some("openalex:S42"))
    assertEquals(w.authors.map(_.rawName), Vector("J. Alpha", "B. Gamma"))
    assertEquals(
      w.authors.map(_.normalizedName),
      w.authors.map(a => Names.normalizedName(a.rawName))
    )
    assertEquals(w.authors.head.orcid, Some("0000-0002-1825-0097"))
    assertEquals(w.authors.head.sourceAuthorId, Some("https://openalex.org/A1"))
    assertEquals(w.authors.head.affiliationRaw, Some("Test University, Berlin"))
    assertEquals(w.authors.head.mentionId, MentionId.of(SourceType.OPENALEX, "W100", 0))
    assertEquals(w.topicIds, Vector("openalex:T10"))
    assertEquals(Wire.decode[WorkRecord](json), Right(w))
    val (text, _) = n.workTexts.head
    assertEquals(text.text, "We study multiline and study titles.")
    assertEquals(text.textHash, TextHash.of(text.text))
    assertEquals(w.abstractTextRef, Some(text.workTextId))
    assertEquals(
      text.workTextId,
      WorkTextId.of(w.workId, WorkTextType.ABSTRACT, SourceType.OPENALEX, "W100", text.textHash)
    )
    assertEquals(text.reuseAllowed, false)
    assert(text.reuseBasis.contains("dataset-manifest.yaml"))
    assertEquals(
      n.topics.map(t => (t._1.topicId, t._1.parentTopicId)),
      Vector(
        "openalex:T10" -> Some("openalex:subfields/1700"),
        "openalex:subfields/1700" -> Some("openalex:fields/17"),
        "openalex:fields/17" -> Some("openalex:domains/3"),
        "openalex:domains/3" -> None
      )
    )
    assertEquals(n.institutions.map(_._1.institutionId), Vector("openalex:I7"))
    assertEquals(n.institutions.head._1.countryCode, Some("DE"))
  }

  test("OpenAlex work rejects: no title, malformed DOI, malformed JSON; a bad ORCID is dropped") {
    val ls = lines("sources/openalex-works.jsonl")
    assertEquals(
      OpenAlexWorks.normalize(ls(1), oaCtx).left.map(_.reason),
      Left(RejectReason.MISSING_REQUIRED_FIELD)
    )
    assertEquals(
      OpenAlexWorks.normalize(ls(2), oaCtx).left.map(_.reason),
      Left(RejectReason.INVALID_IDENTIFIER)
    )
    assertEquals(
      OpenAlexWorks.normalize(ls(3), oaCtx).left.map(_.reason),
      Left(RejectReason.MALFORMED_JSON)
    )
    val n = OpenAlexWorks.normalize(ls(4), oaCtx).toOption.get
    assertEquals(n.works.head._1.workId, "openalex:W103")
    assertEquals(n.works.head._1.authors.head.orcid, None)
    assertEquals(n.notes, Vector("INVALID_MENTION_ORCID_DROPPED"))
  }

  test("OpenAlex author: profile with variants, affiliation years, external IDs") {
    val ls = lines("sources/openalex-authors.jsonl")
    val n = OpenAlexAuthors.normalize(ls.head, oaCtx).toOption.get
    val (p, json) = n.profiles.head
    assertEquals(p.sourceAuthorId, "A1")
    assertEquals(p.profileId, SourceAuthorProfileId.of(SourceType.OPENALEX, "A1").toOption.get)
    assertEquals(p.openAlexAuthorId, Some("A1"))
    assertEquals(p.orcid, Some("0000-0002-1825-0097"))
    assertEquals(p.displayName, Some("José Alpha"))
    assertEquals(p.nameVariants, Vector("J. Alpha", "Alpha, José"))
    assertEquals(
      p.affiliations.map(a => (a.organizationName, a.institutionId, a.startYear, a.endYear)),
      Vector(("Test University", Some("openalex:I7"), Some(2019), Some(2021)))
    )
    assertEquals(p.externalIds.map(_.idType), Vector("scopus"))
    assertEquals(Wire.decode[SourceAuthorProfile](json), Right(p))
    assertEquals(n.institutions.map(_._1.institutionId), Vector("openalex:I7"))
    assertEquals(
      OpenAlexAuthors.normalize(ls(1), oaCtx).left.map(_.reason),
      Left(RejectReason.INVALID_IDENTIFIER)
    )
  }

  test(
    "Crossref work: DOI work ID, ordered authors incl. an organization, JATS abstract stripped"
  ) {
    val c = ctx(SourceType.CROSSREF, "api-2026-11-13")
    val ls = lines("sources/crossref-works.jsonl")
    val n = CrossrefWorks.normalize(ls.head, c).toOption.get
    val w = n.works.head._1
    assertEquals(w.workId, "doi:10.5555/test.0005")
    assertEquals(w.sourceRecordId, "10.5555/TEST.0005")
    assertEquals(w.year, Some(2023))
    assertEquals(w.authors.map(_.rawName), Vector("Ann One", "Bob Two", "The Test Consortium"))
    assertEquals(w.authors.head.orcid, Some("0000-0002-1825-0097"))
    assertEquals(w.authors.head.affiliationRaw, Some("Lab A; Lab B"))
    val t = n.workTexts.head._1
    assertEquals(t.text, "An abstract with markup.")
    assertEquals(t.reuseAllowed, false)
    assertEquals(w.abstractTextRef, Some(t.workTextId))
    assertEquals(
      CrossrefWorks.normalize(ls(1), c).left.map(r => (r.reason, r.missingKey)),
      Left((RejectReason.MISSING_REQUIRED_FIELD, true))
    )
  }

  test("ORCID record: names, other names, external IDs, employment and education with ROR") {
    val c = ctx(SourceType.ORCID, "2026-10-13")
    val bytes = Files.readAllBytes(TestSupport.fixture("sources/orcid/0000-0002-1825-0097.xml"))
    val (p, json) =
      OrcidRecords.normalize(bytes, "0000-0002-1825-0097", c).toOption.get.profiles.head
    assertEquals(p.sourceAuthorId, "0000-0002-1825-0097")
    assertEquals(p.orcid, Some("0000-0002-1825-0097"))
    assertEquals(p.givenNames, Some("José"))
    assertEquals(p.familyName, Some("Alpha"))
    assertEquals(p.displayName, Some("José Alpha"))
    assertEquals(p.nameVariants, Vector("J. Alpha"))
    assertEquals(p.externalIds, Vector(ExternalId("Scopus Author ID", "123")))
    assertEquals(
      p.affiliations.map(a =>
        (a.kind, a.organizationName, a.institutionId, a.role, a.startYear, a.endYear)
      ),
      Vector(
        (AffiliationKind.EMPLOYMENT, "Test Institute", None, Some("Researcher"), Some(2015), None),
        (
          AffiliationKind.EDUCATION,
          "Test University",
          Some("ror:000test00"),
          Some("PhD"),
          Some(2010),
          Some(2014)
        )
      )
    )
    assertEquals(Wire.decode[SourceAuthorProfile](json), Right(p))
  }

  test("ORCID error document and committed sample records") {
    val c = ctx(SourceType.ORCID, "2026-10-13")
    val locked =
      Files.readAllBytes(TestSupport.fixture("sources/orcid/0000-0001-0000-0000-locked.xml"))
    val r = OrcidRecords.normalize(locked, "locked", c).left.toOption.get
    assertEquals(r.reason, RejectReason.UNSUPPORTED_RECORD_TYPE)
    assert(r.detail.contains("409"))
    val samples = TestSupport.repoRoot.resolve("datasets/samples/orcid")
    val files = Files
      .list(samples)
      .iterator
      .asScala
      .toVector
      .filter(_.toString.endsWith(".xml"))
      .sortBy(_.toString)
    val results =
      files.map(f => OrcidRecords.normalize(Files.readAllBytes(f), f.getFileName.toString, c))
    assertEquals(results.count(_.isRight), files.size - 1)
    assertEquals(
      results.collect { case Left(x) => x.reason },
      Vector(RejectReason.UNSUPPORTED_RECORD_TYPE)
    )
  }

  test("committed OpenAlex and Crossref samples normalize without rejects") {
    val s = TestSupport.repoRoot.resolve("datasets/samples")
    def all(rel: String) =
      Files.readAllLines(s.resolve(rel), StandardCharsets.UTF_8).asScala.toVector
    all("openalex/works-linked-dblp.jsonl").foreach(l =>
      assert(OpenAlexWorks.normalize(l, oaCtx).isRight, l.take(80))
    )
    all("openalex/works-snapshot-2026-10-14-head.jsonl").foreach(l =>
      assert(OpenAlexWorks.normalize(l, oaCtx).isRight, l.take(80))
    )
    all("openalex/authors-linked-dblp.jsonl").foreach(l =>
      assert(OpenAlexAuthors.normalize(l, oaCtx).isRight, l.take(80))
    )
    val cr = ctx(SourceType.CROSSREF, "api-2026-11-13")
    all("crossref/works-linked-dblp.jsonl").foreach(l =>
      assert(CrossrefWorks.normalize(l, cr).isRight, l.take(80))
    )
  }

  // Phase 5 Session B (Phase 4 review Q1): records nested deeper than NestingLimits.MaxDepth are
  // rejected as malformed, never a StackOverflowError that stops the J02 task.
  test("JSON lines nested deeper than the limit are MALFORMED_JSON rejects (Q1)") {
    val max = scholarchain.hadoop.common.NestingLimits.MaxDepth
    def nested(levels: Int) =
      "{\"id\":\"https://openalex.org/W1\",\"x\":" + "[" * (levels - 1) + "]" * (levels - 1) + "}"
    // At the limit (the object plus max - 1 arrays): parsed.
    assert(J.parse(nested(max)).isRight)
    // Brackets inside strings do not count.
    assert(J.parse("{\"t\":\"" + "[" * 5000 + "\"}").isRight)
    for levels <- Vector(max + 1, 200000) do
      val r = J.parse(nested(levels)).left.toOption.get
      assertEquals(r.reason, RejectReason.MALFORMED_JSON, s"$levels levels")
      assert(r.detail.contains("nesting depth"), r.detail)
      for normalize <- Vector(
          OpenAlexWorks.normalize(nested(levels), oaCtx),
          OpenAlexAuthors.normalize(nested(levels), oaCtx),
          CrossrefWorks.normalize(nested(levels), ctx(SourceType.CROSSREF, "api-2026-11-13"))
        )
      do assertEquals(normalize.left.map(_.reason), Left(RejectReason.MALFORMED_JSON))
    assertEquals(scholarchain.hadoop.common.NestingLimits.jsonDepth("[{\"a\\\"[\":[1]}]"), 3)
  }

  test("ORCID files nested deeper than the limit are MALFORMED_XML rejects (Q1)") {
    val max = scholarchain.hadoop.common.NestingLimits.MaxDepth
    val c = ctx(SourceType.ORCID, "2026-10-13")
    val ns = "xmlns:record=\"http://www.orcid.org/ns/record\""
    def doc(levels: Int) =
      s"<?xml version=\"1.0\"?><record:record $ns>" + "<x>" * (levels - 1) + "</x>" * (levels - 1) +
        "</record:record>"
    for levels <- Vector(max + 1, 100000) do
      val r = OrcidRecords.normalize(doc(levels).getBytes(StandardCharsets.UTF_8), "deep", c)
      assertEquals(r.left.map(_.reason), Left(RejectReason.MALFORMED_XML), s"$levels levels")
    // At the limit the file parses (and is then judged as an ORCID record, not as malformed XML).
    val atMax = OrcidRecords.normalize(doc(max).getBytes(StandardCharsets.UTF_8), "deep", c)
    assert(atMax.left.forall(_.reason != RejectReason.MALFORMED_XML), atMax.toString)
  }
