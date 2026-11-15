package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.*
import scholarchain.hadoop.common.{Counters, InputMode, InputSpec, OutputNames}
import scholarchain.hadoop.sources.SourceTags

/** Malformed inputs for every external source (Phase 4 step 4): malformed JSON lines for OpenAlex
  * works, OpenAlex authors, and Crossref, and malformed, DOCTYPE-bearing, and empty ORCID XML
  * files. Each must reach the J02 reject output with its dataset, input file, offset, reason, and
  * excerpt; valid neighbours must still be accepted (`hadoop-engineer`).
  */
class MalformedSourceInputsSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val oaWorks = Vector(
    "{\"id\": \"https://openalex.org/W900\", \"title\": \"Valid work\"}",
    "{\"id\": \"https://openalex.org/W901\", \"title\": \"Truncated",
    "[1, 2, 3]",
    "\"just a string\"",
    "",
    "null",
    "{\"id\": \"https://openalex.org/W902\", \"title\": \"x\" \"extra\": 1}",
    "{'id': 'https://openalex.org/W903', 'title': 'single quotes'}"
  )
  private val oaAuthors = Vector(
    "{\"id\": \"https://openalex.org/A900\", \"display_name\": \"Valid Author\"}",
    "{\"id\": \"https://openalex.org/A901\",",
    "}{"
  )
  private val crossref = Vector(
    "{\"message\": {\"DOI\": \"10.5555/valid.1\", \"title\": [\"Valid Crossref\"]}}",
    "{\"message\": {\"DOI\": \"10.5555/x\"",
    "{\"message\": [}",
    cps(0x0, 0x1) + " binary garbage " + cps(0xff)
  )

  private val orcidHead =
    "<?xml version='1.0' encoding='UTF-8'?>\n<record:record " +
      "xmlns:common=\"http://www.orcid.org/ns/common\" " +
      "xmlns:person=\"http://www.orcid.org/ns/person\" " +
      "xmlns:personal-details=\"http://www.orcid.org/ns/personal-details\" " +
      "xmlns:record=\"http://www.orcid.org/ns/record\">"
  private val orcidValid = orcidHead +
    "<common:orcid-identifier><common:path>0000-0002-1825-0097</common:path>" +
    "</common:orcid-identifier><person:person><person:name>" +
    "<personal-details:given-names>Valid</personal-details:given-names>" +
    "<personal-details:family-name>Person</personal-details:family-name>" +
    "</person:name></person:person></record:record>"
  private val orcidMalformed = orcidHead + "<common:orcid-identifier><unclosed></record:record>"
  private val orcidDoctype =
    "<?xml version='1.0'?>\n<!DOCTYPE record [<!ENTITY xxe SYSTEM " +
      "\"file:///nonexistent/scholarchain-xxe-probe\">]>\n" +
      orcidHead.substring(orcidHead.indexOf("<record:record")) + "&xxe;</record:record>"

  private def joinLines(xs: Vector[String]) = xs.mkString("\n") + "\n"

  /** Byte offset of line `i` (UTF-8). */
  private def offsetOf(xs: Vector[String], i: Int): Long =
    xs.take(i).map(l => l.getBytes(StandardCharsets.UTF_8).length + 1L).sum

  test("malformed lines and files of every source reach the J02 reject output") {
    val root = workDir("malformed")
    val in = root.resolve("in")
    val w = write(in.resolve("openalex-works.jsonl"), joinLines(oaWorks))
    val a = write(in.resolve("openalex-authors.jsonl"), joinLines(oaAuthors))
    val c = write(in.resolve("crossref-works.jsonl"), joinLines(crossref))
    write(in.resolve("orcid/0000-0002-1825-0097.xml"), orcidValid)
    write(in.resolve("orcid/0000-0001-0000-0001.xml"), orcidMalformed)
    write(in.resolve("orcid/0000-0001-0000-0002.xml"), orcidDoctype)
    write(in.resolve("orcid/0000-0001-0000-0003.xml"), "")
    write(in.resolve("orcid/README.txt"), "not an ORCID record and not .xml")
    val r = runJ02(
      root,
      settings(),
      Vector(
        InputSpec(
          SourceTags.OpenAlexWorks,
          w.toString,
          InputMode.LINES,
          Some(SourceType.OPENALEX),
          "oa-s"
        ),
        InputSpec(
          SourceTags.OpenAlexAuthors,
          a.toString,
          InputMode.LINES,
          Some(SourceType.OPENALEX),
          "oa-s"
        ),
        InputSpec(
          SourceTags.CrossrefWorks,
          c.toString,
          InputMode.LINES,
          Some(SourceType.CROSSREF),
          "cr-s"
        ),
        InputSpec(
          SourceTags.Orcid,
          in.resolve("orcid").toString,
          InputMode.WHOLE_FILE,
          Some(SourceType.ORCID),
          "or-s",
          Some(".xml")
        )
      )
    )
    val rej = rejects(r.c, r.dir)
    def found(file: String) =
      rej.filter(_.inputName.contains(file)).map(x => (x.byteOffset, x.reasonCode)).sortBy(_._1)

    val malformedJson = RejectReason.MALFORMED_JSON
    assertEquals(
      found("openalex-works.jsonl"),
      Vector(1, 2, 3, 5, 6, 7).map(i => (Some(offsetOf(oaWorks, i)), malformedJson))
    )
    assertEquals(
      found("openalex-authors.jsonl"),
      Vector(1, 2).map(i => (Some(offsetOf(oaAuthors, i)), malformedJson))
    )
    assertEquals(
      found("crossref-works.jsonl"),
      Vector(1, 2, 3).map(i => (Some(offsetOf(crossref, i)), malformedJson))
    )
    val orcidRejects = rej.filter(_.sourceType == SourceType.ORCID)
    assertEquals(
      orcidRejects.map(x => (x.sourceRecordKey, x.reasonCode)).sortBy(_._1.toString),
      Vector(
        (Some("0000-0001-0000-0001"), RejectReason.MALFORMED_XML),
        (Some("0000-0001-0000-0002"), RejectReason.MALFORMED_XML),
        (Some("0000-0001-0000-0003"), RejectReason.MALFORMED_XML)
      )
    )
    // Every reject names its dataset, snapshot, and raw bytes.
    rej.foreach { x =>
      val expected = x.inputName match
        case Some(n) if n.startsWith("crossref") => (SourceType.CROSSREF, "cr-s")
        case Some(n) if n.startsWith("openalex") => (SourceType.OPENALEX, "oa-s")
        case _                                   => (SourceType.ORCID, "or-s")
      assertEquals((x.sourceType, x.snapshot), expected, x.toString)
      assert(x.rawHash.isDefined, x.toString)
      assertEquals(x.stageId, "J02-source-normalize")
    }
    // The excerpt of a malformed line is the line itself.
    assert(
      rej.exists(
        _.excerpt.contains("{\"id\": \"https://openalex.org/W901\", \"title\": \"Truncated")
      ),
      rej.map(_.excerpt).toString
    )
    // No partial output from a malformed record, and no XXE content anywhere.
    val works = records[WorkRecord](r.c, new HPath(r.dir, OutputNames.Works))
    assertEquals(
      works.map(_.sourceRecordId).sorted,
      Vector("10.5555/valid.1", "W900")
    )
    val profiles = records[SourceAuthorProfile](r.c, new HPath(r.dir, OutputNames.Profiles))
    assertEquals(profiles.map(_.sourceAuthorId).sorted, Vector("0000-0002-1825-0097", "A900"))
    assert(!profiles.exists(_.displayName.exists(_.contains("xxe"))))

    // Exact counts: 13 non-blank lines + 4 ORCID .xml files read; 1 blank line skipped.
    assertEquals(r.result.counter(Counters.Input), 7L + 3L + 4L + 4L)
    assertEquals(r.result.counter("BLANK_LINES_SKIPPED", Counters.DetailGroup), 1L)
    assertEquals(r.result.counter(Counters.Rejected), rej.size.toLong)
    assertEquals(rej.size, 6 + 2 + 3 + 3)
    assertEquals(r.result.counter("REJECT_MALFORMED_JSON", Counters.DetailGroup), 11L)
    assertEquals(r.result.counter("REJECT_MALFORMED_XML", Counters.DetailGroup), 3L)
    assertEquals(r.result.counter(Counters.Accepted), (works.size + profiles.size).toLong)
  }

  test("a malformed line keeps its own reject when the file is split across mappers") {
    val root = workDir("malformed-split")
    val w = write(root.resolve("in/openalex-works.jsonl"), joinLines(oaWorks))
    val c = conf(root)
    val out = stageDir(root, scholarchain.hadoop.common.Stage.J02)
    val job = scholarchain.hadoop.sources.SourceNormalizeJob.configure(
      c,
      settings(reducers = 3),
      Vector(
        InputSpec(
          SourceTags.OpenAlexWorks,
          w.toString,
          InputMode.LINES,
          Some(SourceType.OPENALEX),
          "s"
        )
      ),
      out
    )
    job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.maxsize", 17L)
    val res =
      scholarchain.hadoop.common.JobSupport.run(job, scholarchain.hadoop.common.Stage.J02, out)
    val rej = rejects(c, out)
    assertEquals(
      rej.map(_.byteOffset).sorted,
      Vector(1, 2, 3, 5, 6, 7).map(i => Some(offsetOf(oaWorks, i)))
    )
    assertEquals(res.counter(Counters.Input), 7L)
    assertEquals(res.counter(Counters.Accepted), 1L)
  }
