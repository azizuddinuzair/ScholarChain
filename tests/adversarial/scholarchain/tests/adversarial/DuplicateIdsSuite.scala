package scholarchain.tests.adversarial

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.*
import scholarchain.hadoop.common.{Counters, InputMode, InputSpec, OutputNames}
import scholarchain.hadoop.sources.SourceTags

/** Duplicate identifiers (Phase 4 step 4): a DBLP key repeated in one file, an OpenAlex record
  * repeated in one file, two DBLP keys that share one DOI, and one DOI spelled differently in DBLP,
  * OpenAlex, and Crossref. Jobs J01, J02, J03, J04, J07 (`hadoop-engineer`).
  */
class DuplicateIdsSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val doiWorkId = "doi:10.5555/dup.1"

  test("duplicate DBLP keys, repeated source records, and one DOI across three sources") {
    val root = workDir("dup")
    val dblp = write(
      root.resolve("in/dup.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          article(
            "journals/dup/A20",
            "First copy",
            Seq("Ann Lee", "Bo Kim"),
            extra = "<ee>https://doi.org/10.5555/DUP.1</ee>"
          ),
          article(
            "journals/dup/B20",
            "Same DOI, other key",
            Seq("Ann Lee", "Bo Kim"),
            extra = "<ee>https://dx.doi.org/10.5555/dup.1</ee>"
          ),
          article("journals/dup/A20", "Second copy of A20", Seq("Cy Dee"))
        )
      )
    )
    val oaLine =
      "{\"id\": \"https://openalex.org/W950\", \"doi\": \"https://doi.org/10.5555/Dup.1\", " +
        "\"title\": \"First copy\", \"publication_year\": 2020, \"authorships\": " +
        "[{\"raw_author_name\": \"Ann Lee\"}, {\"raw_author_name\": \"Bo Kim\"}]}"
    val oa = write(root.resolve("in/openalex.jsonl"), oaLine + "\n" + oaLine + "\n")
    val cr = write(
      root.resolve("in/crossref.jsonl"),
      "{\"message\": {\"DOI\": \"10.5555/DUP.1\", \"title\": [\"First copy\"], " +
        "\"author\": [{\"given\": \"Ann\", \"family\": \"Lee\"}]}}\n"
    )
    val s = settings()

    // J01: the first copy of a repeated DBLP key (by input order) is kept; the second is a
    // DUPLICATE_RECORD reject pointing at the second copy's byte offset.
    val r01 = runJ01(root, s, dblp)
    val works01 = records[WorkRecord](r01.c, new HPath(r01.dir, OutputNames.Works))
    assertEquals(
      works01.map(_.sourceRecordId).sorted,
      Vector("journals/dup/A20", "journals/dup/B20")
    )
    assertEquals(
      works01.find(_.sourceRecordId == "journals/dup/A20").map(_.title),
      Some("First copy")
    )
    val rej01 = rejects(r01.c, r01.dir)
    assertEquals(
      rej01.map(r => (r.sourceRecordKey, r.reasonCode)),
      Vector((Some("journals/dup/A20"), RejectReason.DUPLICATE_RECORD))
    )
    val secondOffset = java.nio.file.Files.readString(dblp).indexOf("Second copy of A20")
    val dupOffset = rej01.head.byteOffset.get
    assert(dupOffset > 0 && dupOffset < secondOffset, s"$dupOffset should precede $secondOffset")
    assertEquals(r01.result.counter(Counters.Duplicate), 1L)
    // DOIs are case-insensitive: both DBLP spellings give one work ID.
    assertEquals(works01.map(_.workId).distinct, Vector(doiWorkId))

    // J02: the repeated OpenAlex line is a duplicate; Crossref's upper-case DOI gives the same ID.
    val r02 = runJ02(
      root,
      s,
      Vector(
        InputSpec(
          SourceTags.OpenAlexWorks,
          oa.toString,
          InputMode.LINES,
          Some(SourceType.OPENALEX),
          "s"
        ),
        InputSpec(
          SourceTags.CrossrefWorks,
          cr.toString,
          InputMode.LINES,
          Some(SourceType.CROSSREF),
          "s"
        )
      )
    )
    val works02 = records[WorkRecord](r02.c, new HPath(r02.dir, OutputNames.Works))
    assertEquals(
      works02.map(w => s"${w.source} ${w.workId}").sorted,
      Vector(s"CROSSREF $doiWorkId", s"OPENALEX $doiWorkId")
    )
    val rej02 = rejects(r02.c, r02.dir)
    assertEquals(
      rej02.map(r => (r.sourceType, r.sourceRecordKey, r.reasonCode)),
      Vector((SourceType.OPENALEX, Some("W950"), RejectReason.DUPLICATE_RECORD))
    )
    assertEquals(r02.result.counter(Counters.Duplicate), 1L)

    // J03: one exact-DOI group with all four source records; two DBLP records sharing the DOI are
    // a within-source duplicate.
    val r03 = runJ03(root, s)
    val groups = lines(r03.c, new HPath(r03.dir, OutputNames.ExactIndex)).map(ujson.read(_))
    val doiGroup = groups.filter(_("key").str == s"er-v1/WD/$doiWorkId")
    assertEquals(doiGroup.size, 1)
    assertEquals(
      doiGroup.head("entries").arr.map(_("id").str).toVector.sorted,
      Vector(
        "CROSSREF:10.5555/DUP.1",
        "DBLP:journals/dup/A20",
        "DBLP:journals/dup/B20",
        "OPENALEX:W950"
      )
    )
    assertEquals(r03.result.counter(Counters.Duplicate), 1L)

    // J04: every cross-source pair of the DOI group becomes one WORK candidate.
    val r04 = runJ04(root, s)
    val cands = records[MatchCandidate](r04.c, new HPath(r04.dir, OutputNames.Candidates))
    val workCands = cands.filter(_.blockingKey == s"er-v1/WD/$doiWorkId")
    assert(workCands.forall(_.entityKind == MatchEntityKind.WORK))
    assert(workCands.forall(_.targetId == doiWorkId))
    // 4 records sharing a DOI give C(4,2) = 6 candidates: DBLP-DBLP once, DBLP-OPENALEX twice,
    // DBLP-CROSSREF twice, OPENALEX-CROSSREF once; each pair names both source records.
    val pairs = workCands
      .map(_.provenance.sources.map(src => s"${src.dataset}:${src.sourceRecordId}").sorted)
      .sortBy(_.mkString(" "))
    assertEquals(
      pairs,
      Vector(
        Vector("CROSSREF:10.5555/DUP.1", "DBLP:journals/dup/A20"),
        Vector("CROSSREF:10.5555/DUP.1", "DBLP:journals/dup/B20"),
        Vector("CROSSREF:10.5555/DUP.1", "OPENALEX:W950"),
        Vector("DBLP:journals/dup/A20", "DBLP:journals/dup/B20"),
        Vector("DBLP:journals/dup/A20", "OPENALEX:W950"),
        Vector("DBLP:journals/dup/B20", "OPENALEX:W950")
      )
    )
    assertEquals(r04.result.counter(Counters.EmittedPair), cands.size.toLong)

    // J07: one team per work ID; the second DBLP key with the same DOI is a DUPLICATE_RECORD.
    val r07 = runJ07(root, s)
    val teams = records[MentionTeam](r07.c, new HPath(r07.dir, OutputNames.Teams))
    assertEquals(teams.map(_.workId), Vector(doiWorkId))
    assertEquals(teams.head.provenance.sources.map(_.sourceRecordId), Vector("journals/dup/A20"))
    val rej07 = rejects(r07.c, r07.dir)
    assertEquals(
      rej07.map(r => (r.sourceRecordKey, r.reasonCode)),
      Vector((Some("journals/dup/B20"), RejectReason.DUPLICATE_RECORD))
    )
    assertEquals(r07.result.counter(Counters.Duplicate), 1L)
  }
