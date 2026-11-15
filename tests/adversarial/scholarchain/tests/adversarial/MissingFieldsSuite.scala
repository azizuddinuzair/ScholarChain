package scholarchain.tests.adversarial

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.*
import scholarchain.hadoop.common.{Counters, OutputNames, Stage}
import scholarchain.hadoop.sources.*

/** Missing optional and missing required fields (Phase 4 step 4) for DBLP (J01) and the three
  * external sources (J02 normalizers). A missing optional field gives an accepted record with the
  * field absent; a missing required field gives a reject with reason MISSING_REQUIRED_FIELD, and a
  * missing identifier is also counted as a missing key. Owner of the behaviour: `hadoop-engineer`.
  */
class MissingFieldsSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private def ctx(ds: SourceType) = NormContext(Stage.J02.stageId, runId, ds, "s", "er-v1")

  private def ok(r: Either[SourceReject, Normalized]): Normalized =
    r.fold(e => fail(s"expected acceptance, got ${e.reason}: ${e.detail}"), identity)

  private def missing(r: Either[SourceReject, Normalized], missingKey: Boolean): SourceReject =
    r match
      case Right(n) => fail(s"expected MISSING_REQUIRED_FIELD, got $n")
      case Left(e)  =>
        assertEquals(e.reason, RejectReason.MISSING_REQUIRED_FIELD, e.detail)
        assertEquals(e.missingKey, missingKey, e.detail)
        e

  test("DBLP: a record with only key and title is accepted with every optional field absent") {
    val w =
      accepted("<article key=\"journals/mf/OnlyTitle20\"><title>Only a title</title></article>")
    assertEquals(w.workId, "dblp:journals/mf/OnlyTitle20")
    assertEquals(w.year, None)
    assertEquals(w.venueId, None)
    assertEquals(w.doi, None)
    assertEquals(w.arxivId, None)
    assertEquals(w.authors, Vector.empty)
    // An empty optional element is the same as an absent one.
    val e = accepted(
      "<article key=\"journals/mf/EmptyYear20\"><author>Ann Lee</author><title>T</title>" +
        "<year></year><journal></journal><ee></ee></article>"
    )
    assertEquals((e.year, e.venueId, e.doi), (None, None, None))
  }

  test("DBLP: missing key, missing title, and blank titles are MISSING_REQUIRED_FIELD rejects") {
    val noKey =
      rejected("<article mdate=\"2020-01-01\"><author>A B</author><title>No key</title></article>")
    assertEquals(noKey.reject.reasonCode, RejectReason.MISSING_REQUIRED_FIELD)
    assert(noKey.missingKey, "a record without a key is counted as a missing key")
    for (label, xml) <- Vector(
        "no title" -> "<article key=\"journals/mf/NoTitle20\"><author>A B</author></article>",
        "empty title" -> "<article key=\"journals/mf/Empty20\"><title></title></article>",
        "blank title" -> "<article key=\"journals/mf/Blank20\"><title> \n\t </title></article>",
        "markup-only title" -> "<article key=\"journals/mf/Markup20\"><title><i> </i></title></article>"
      )
    do
      val r = rejected(xml)
      assertEquals(r.reject.reasonCode, RejectReason.MISSING_REQUIRED_FIELD, label)
      assert(!r.missingKey, label)
      assert(r.reject.sourceRecordKey.exists(_.startsWith("journals/mf/")), label)
  }

  test("DBLP: an author element with no name is never accepted as a blank mention") {
    extract(
      "<article key=\"journals/mf/BlankAuthor20\"><author> </author><title>T</title></article>"
    ) match
      case ExtractOutcomeAccepted(w) =>
        assert(w.authors.forall(_.rawName.trim.nonEmpty), s"blank author accepted: ${w.authors}")
      case _ => ()
  }

  test("J01: missing-field rejects are written and counted exactly") {
    val root = workDir("missing-j01")
    val file = write(
      root.resolve("missing.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          "<article key=\"journals/mf/OnlyTitle20\"><title>Only a title</title></article>",
          "<article mdate=\"2020-01-01\"><author>A B</author><title>No key</title></article>",
          "<article key=\"journals/mf/NoTitle20\"><author>A B</author><year>2020</year></article>",
          "<article key=\"journals/mf/Blank20\"><title>   </title></article>"
        )
      )
    )
    val r = runJ01(root, settings(), file)
    val works = records[WorkRecord](r.c, new HPath(r.dir, OutputNames.Works))
    assertEquals(works.map(_.sourceRecordId), Vector("journals/mf/OnlyTitle20"))
    val rej = rejects(r.c, r.dir)
    assertEquals(rej.map(_.reasonCode).distinct, Vector(RejectReason.MISSING_REQUIRED_FIELD))
    assertEquals(rej.size, 3)
    assertEquals(r.result.counter(Counters.Input), 4L)
    assertEquals(r.result.counter(Counters.Rejected), 3L)
    assertEquals(r.result.counter(Counters.MissingKey), 1L)
    assertEquals(r.result.counter("REJECT_MISSING_REQUIRED_FIELD", Counters.DetailGroup), 3L)
    // The keyless record is identified by input file and byte offset instead of a key.
    val keyless = rej.filter(_.sourceRecordKey.isEmpty)
    assertEquals(keyless.size, 1)
    assert(keyless.head.byteOffset.isDefined && keyless.head.inputName.contains("missing.xml"))
  }

  test("OpenAlex works: optional fields may be absent; id, title, and author names are required") {
    val c = ctx(SourceType.OPENALEX)
    val n = ok(
      OpenAlexWorks.normalize("{\"id\": \"https://openalex.org/W7\", \"title\": \"Only title\"}", c)
    )
    val w = n.works.head._1
    assertEquals(w.workId, "openalex:W7")
    assertEquals((w.year, w.venueId, w.doi, w.abstractTextRef), (None, None, None, None))
    assertEquals(w.authors, Vector.empty)
    assertEquals(n.workTexts, Vector.empty)
    // Explicit nulls are absent values, not errors.
    ok(
      OpenAlexWorks.normalize(
        "{\"id\": \"https://openalex.org/W8\", \"title\": \"Nulls\", \"doi\": null, " +
          "\"publication_year\": null, \"authorships\": null, \"topics\": null}",
        c
      )
    )
    missing(OpenAlexWorks.normalize("{}", c), missingKey = true)
    missing(OpenAlexWorks.normalize("{\"id\": null, \"title\": \"T\"}", c), missingKey = true)
    missing(OpenAlexWorks.normalize("{\"id\": \"https://openalex.org/W5\"}", c), missingKey = false)
    missing(
      OpenAlexWorks.normalize("{\"id\": \"https://openalex.org/W6\", \"title\": \"   \"}", c),
      missingKey = false
    )
    missing(
      OpenAlexWorks.normalize(
        "{\"id\": \"https://openalex.org/W9\", \"title\": \"T\", \"authorships\": [{\"author\": {}}]}",
        c
      ),
      missingKey = false
    )
  }

  test("OpenAlex authors: the id is required; every other field is optional") {
    val c = ctx(SourceType.OPENALEX)
    missing(OpenAlexAuthors.normalize("{\"display_name\": \"No Id\"}", c), missingKey = true)
    val p =
      ok(OpenAlexAuthors.normalize("{\"id\": \"https://openalex.org/A7\"}", c)).profiles.head._1
    assertEquals(p.sourceAuthorId, "A7")
    assertEquals((p.displayName, p.orcid, p.affiliations), (None, None, Vector.empty))
  }

  test("Crossref: DOI, title, and author names are required; dates and authors are optional") {
    val c = ctx(SourceType.CROSSREF)
    missing(CrossrefWorks.normalize("{\"message\": {}}", c), missingKey = true)
    missing(
      CrossrefWorks.normalize("{\"message\": {\"DOI\": \"10.5555/mf.1\"}}", c),
      missingKey = false
    )
    missing(
      CrossrefWorks.normalize(
        "{\"message\": {\"DOI\": \"10.5555/mf.2\", \"title\": [\"T\"], " +
          "\"author\": [{\"sequence\": \"first\"}]}}",
        c
      ),
      missingKey = false
    )
    // The bare message form, with no author list and no dates.
    val w = ok(
      CrossrefWorks.normalize("{\"DOI\": \"10.5555/MF.3\", \"title\": [\"Bare\"]}", c)
    ).works.head._1
    assertEquals(w.workId, "doi:10.5555/mf.3")
    assertEquals((w.year, w.authors), (None, Vector.empty))
  }

  private val orcidHead =
    "<?xml version='1.0' encoding='UTF-8'?>\n<record:record " +
      "xmlns:common=\"http://www.orcid.org/ns/common\" " +
      "xmlns:person=\"http://www.orcid.org/ns/person\" " +
      "xmlns:record=\"http://www.orcid.org/ns/record\">"

  test("ORCID: the orcid-identifier path is required; the person section is optional") {
    val c = ctx(SourceType.ORCID)
    val none = OrcidRecords.normalize((orcidHead + "</record:record>").getBytes("UTF-8"), "x", c)
    missing(none, missingKey = true)
    val minimal = orcidHead +
      "<common:orcid-identifier><common:path>0000-0002-1825-0097</common:path>" +
      "</common:orcid-identifier></record:record>"
    val p = ok(
      OrcidRecords.normalize(minimal.getBytes("UTF-8"), "0000-0002-1825-0097", c)
    ).profiles.head._1
    assertEquals(p.sourceAuthorId, "0000-0002-1825-0097")
    assertEquals((p.displayName, p.givenNames, p.familyName), (None, None, None))
  }

/** Matches an accepted J01 extraction outcome. */
object ExtractOutcomeAccepted:
  def unapply(o: scholarchain.hadoop.dblp.ExtractOutcome): Option[WorkRecord] = o match
    case scholarchain.hadoop.dblp.ExtractOutcome.Accepted(w, _, _, _) => Some(w)
    case _                                                            => None
