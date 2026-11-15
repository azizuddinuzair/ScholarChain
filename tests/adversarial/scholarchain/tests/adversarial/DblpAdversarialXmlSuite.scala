package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.*
import scholarchain.hadoop.common.{Counters, OutputNames}
import scholarchain.hadoop.pipeline.OutputDigest

/** Adversarial DBLP XML (Phase 4 step 4): entity declarations in the internal DTD subset, external
  * entities, undefined entities, entity declarations inside a record, CDATA, nested markup in
  * titles, self-closing and multi-line start tags, and records that straddle input-split
  * boundaries. Behaviour under test: `modules/hadoop` J01 (`hadoop-engineer`).
  */
class DblpAdversarialXmlSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  /** Declarations that an attacker controls in the file prolog. The pipeline reads entities only
    * from the committed DTD, so neither must ever be expanded.
    */
  private val internalSubset =
    """<!ENTITY evil "INJECTED-ENTITY-TEXT">
      |<!ENTITY xxe SYSTEM "file:///nonexistent/scholarchain-xxe-probe">""".stripMargin

  private val fixtureRecords = Vector(
    article(
      "journals/adv/Entity20",
      "Declared entities: &Auml;rger &amp; &eacute;t&eacute;.",
      Seq("J&uuml;rgen M&uuml;ller", "Ren&eacute;e O&apos;Brien")
    ),
    article("journals/adv/Evil20", "Internal subset &evil; entity"),
    article("journals/adv/Xxe20", "External &xxe; entity"),
    article("journals/adv/Undef20", "Undefined &nosuchentity; here"),
    article("journals/adv/DeclInside20", "Declaration inside", extra = "<!ENTITY inner \"x\">"),
    article("journals/adv/Cdata20", "<![CDATA[Fast & <loose> \"quoted\" ]]>titles"),
    article("journals/adv/CdataEnd20", "<![CDATA[a </article> b]]>"),
    "<inproceedings mdate=\"2020-01-01\" key=\"conf/adv/Nested20\"><author>Ann Lee</author>" +
      "<title>H<sub>2</sub>O <i>in <b>vivo</b></i>:\n   a <sup>13</sup>C\tstudy</title>" +
      "<year>2020</year><booktitle>ADV</booktitle></inproceedings>",
    "<article/>",
    "<article\n\tkey=\"journals/adv/Whitespace20\"\n><author>Bo Kim</author>" +
      "<title>Start tag split over lines</title><year>2021</year></article>" +
      "<article key=\"journals/adv/Touching21\"><author>Bo Kim</author>" +
      "<title>Touching records</title><year>2021</year></article>"
  )

  private def adversarialFile(dir: java.nio.file.Path) =
    write(dir.resolve("adversarial.xml"), dblpDoc("UTF-8", fixtureRecords, Some(internalSubset)))

  test("J01: DTD entities expand; internal-subset, external, and undefined entities are rejected") {
    val root = workDir("xml-j01")
    val file = adversarialFile(root)
    val r = runJ01(root, settings(), file)
    val works = records[WorkRecord](r.c, new HPath(r.dir, OutputNames.Works))
    val byKey = works.map(w => w.sourceRecordId -> w).toMap
    val rej = rejects(r.c, r.dir)
    val rejByKey = rej.flatMap(x => x.sourceRecordKey.map(_ -> x.reasonCode)).toMap

    val entity = byKey("journals/adv/Entity20")
    val (aUml, eAcute, uUml) = (cps(0xc4), cps(0xe9), cps(0xfc))
    assertEquals(entity.title, s"Declared entities: ${aUml}rger & ${eAcute}t$eAcute.")
    assertEquals(
      entity.authors.map(_.rawName),
      Vector(s"J${uUml}rgen M${uUml}ller", s"Ren${eAcute}e O'Brien")
    )
    assertEquals(entity.authors.map(_.normalizedName), Vector("jurgen muller", "renee obrien"))

    // Entities declared only in the file's internal subset, external entities, undeclared
    // entities, and declarations inside a record never expand: each record is MALFORMED_XML.
    for k <- Vector("Evil20", "Xxe20", "Undef20", "DeclInside20") do
      assertEquals(rejByKey.get(s"journals/adv/$k"), Some(RejectReason.MALFORMED_XML), k)
    assert(!works.exists(_.title.contains("INJECTED")), "internal-subset entity text leaked")
    assert(!works.exists(_.title.contains("scholarchain-xxe-probe")))

    // CDATA content is kept verbatim as text (markup characters are not tags).
    assertEquals(byKey("journals/adv/Cdata20").title, "Fast & <loose> \"quoted\" titles")

    // Nested markup is dropped, its text kept, whitespace (newline, tab) collapsed.
    val nested = byKey("conf/adv/Nested20")
    assertEquals(nested.title, "H2O in vivo: a 13C study")
    assertEquals(nested.normalizedTitle, "h2o in vivo a 13c study")

    // A self-closing record has no key: rejected by byte offset, counted as a missing key.
    assertEquals(
      rej.filter(_.excerpt.contains("<article/>")).map(x => (x.sourceRecordKey, x.reasonCode)),
      Vector((None, RejectReason.MISSING_REQUIRED_FIELD))
    )
    assertEquals(r.result.counter(Counters.MissingKey), 1L)
    // Start tags split over lines and records that touch are both read.
    assert(byKey.contains("journals/adv/Whitespace20"))
    assert(byKey.contains("journals/adv/Touching21"))
    // CDATA holding the record's own end tag: the record is never lost silently.
    assert(
      byKey.contains("journals/adv/CdataEnd20") || rejByKey.contains("journals/adv/CdataEnd20"),
      "CdataEnd20 reached neither works nor rejects"
    )

    // Exact accounting: 11 records in, every one accepted or rejected.
    assertEquals(r.result.counter(Counters.Input), 11L)
    assertEquals(works.size.toLong + rej.size, 11L)
    assertEquals(r.result.counter(Counters.Rejected), rej.size.toLong)
    val venues = lines(r.c, new HPath(r.dir, OutputNames.Venues))
    assertEquals(r.result.counter(Counters.Accepted), works.size.toLong + venues.size)

    // Every reject with an offset points at the start tag of its record in the input bytes.
    val bytes = Files.readAllBytes(file)
    rej.flatMap(_.byteOffset).foreach { off =>
      val at = new String(bytes, off.toInt, 14, StandardCharsets.UTF_8)
      assert(at.startsWith("<article") || at.startsWith("<inproceedings"), s"offset $off: $at")
    }
  }

  test("records straddling every split boundary are read exactly once, in document order") {
    val dir = workDir("xml-splits")
    val file = adversarialFile(dir)
    val whole = readDblp(file)
    assertEquals(whole.size, 11)
    val size = Files.size(file)
    val sizes = (1L to 256L) ++ (257L until size by 37L) ++ Seq(size - 1, size)
    sizes.foreach { s =>
      val split = readDblp(file, s)
      assertEquals(split, whole, s"split size $s")
    }
  }

  test("J01 output and counters do not depend on split size or reducer count") {
    val a = workDir("xml-whole")
    val b = workDir("xml-split53")
    val ra = runJ01(a, settings(reducers = 2), adversarialFile(a))
    val rb = runJ01(b, settings(reducers = 3), adversarialFile(b), maxSplit = Some(53L))
    assert(!ra.result.skipped && !rb.result.skipped)
    assertEquals(rb.result.counter(Counters.Input), 11L)
    assertEquals(
      OutputDigest.mismatches(
        OutputDigest.digests(ra.c, new HPath(a.toString)),
        OutputDigest.digests(rb.c, new HPath(b.toString))
      ),
      Vector.empty
    )
    assertEquals(ra.result.counters(Counters.Group), rb.result.counters(Counters.Group))
  }

  // Regression for review finding M1 (owner: hadoop-engineer; fixed in Phase 4 repair 04 step 4,
  // DblpScanner skips comments). Before the fix the reader found records by scanning bytes for
  // `<type` without XML lexical context, so a record inside an XML comment was extracted as data.
  test("a record inside an XML comment is not extracted") {
    val dir = workDir("xml-comment")
    val file = write(
      dir.resolve("comment.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          "<!-- <article key=\"journals/adv/Commented20\"><author>Ghost Writer</author>" +
            "<title>Commented out</title><year>2020</year></article> -->",
          article("journals/adv/Real20", "Real record")
        )
      )
    )
    val recs = readDblp(file)
    assert(!recs.exists(_.text.contains("Commented20")), recs.map(_.text.take(60)).mkString("\n"))
    assertEquals(recs.size, 1)
  }

  // Regression for review finding M1 (owner: hadoop-engineer; fixed in Phase 4 repair 04 step 4,
  // DblpScanner skips CDATA and DblpSplitPlanner aligns splits to record starts). Before the fix a
  // split that started inside a CDATA section found `<article ` there and emitted a phantom record,
  // so J01 output depended on split size.
  test("CDATA text that looks like a record start does not change records at any split size") {
    val dir = workDir("xml-cdata-phantom")
    val file = write(
      dir.resolve("cdata.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          article(
            "journals/adv/CdataStart20",
            "<![CDATA[quoting <article key=\"journals/adv/Phantom20\"> in a title]]>"
          ),
          article("journals/adv/After20", "After")
        )
      )
    )
    val whole = readDblp(file)
    assertEquals(whole.size, 2)
    val size = Files.size(file)
    (1L to size).foreach(s => assertEquals(readDblp(file, s), whole, s"split size $s"))
  }

  // Regression for review finding M2 (owner: hadoop-engineer; fixed in Phase 4 repair 04 step 4).
  // Before the fix the reader treated a record as self-closing only when `/` directly followed the
  // element name, so `<article key=".."/>` swallowed the next record into one MALFORMED_XML reject.
  test("a self-closing record with attributes does not swallow the next record") {
    val dir = workDir("xml-selfclosing")
    val file = write(
      dir.resolve("selfclosing.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          "<article key=\"journals/adv/SelfClosing20\"/>",
          article("journals/adv/AfterEmpty20", "After an empty record")
        )
      )
    )
    val recs = readDblp(file)
    assertEquals(recs.size, 2, recs.map(_.text).mkString("\n"))
    assertEquals(recs(0).text, "<article key=\"journals/adv/SelfClosing20\"/>")
    assert(recs(1).text.contains("journals/adv/AfterEmpty20"))
  }

  // Regression for review finding M3 (owner: hadoop-engineer; fixed in Phase 4 repair 04 step 4).
  // `</article >` is a well-formed end tag (XML allows whitespace before `>`). Before the fix the
  // reader matched only the exact bytes `</article>` and swallowed the following records.
  test("an end tag with whitespace before '>' does not swallow the following records") {
    val dir = workDir("xml-endtag-ws")
    val file = write(
      dir.resolve("endtag.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          "<article key=\"journals/adv/SpacedEnd20\"><author>Ann Lee</author>" +
            "<title>Spaced end tag</title><year>2020</year></article >",
          "<inproceedings key=\"conf/adv/Next20\"><author>Bo Kim</author>" +
            "<title>Next</title><year>2020</year></inproceedings>",
          article("journals/adv/Last20", "Last")
        )
      )
    )
    val recs = readDblp(file)
    assertEquals(recs.map(_.recordType), Vector("article", "inproceedings", "article"))
    assert(recs(1).text.contains("conf/adv/Next20"))
    assert(recs(2).text.contains("journals/adv/Last20"))
  }

  // Regression for review finding m1 (owners: entity-resolution-engineer for `Titles`, hadoop-engineer
  // for J01; fixed in Phase 4 repair 04 step 2, `Titles.stripMarkup` removes only well-formed tags
  // of listed markup elements). Before the fix the entity-decoded title text `< NP or P >` was
  // treated as a markup tag and deleted from normalizedTitle.
  test("escaped angle brackets in a DBLP title are text, not markup, in normalizedTitle") {
    val w = accepted(article("journals/adv/Escaped20", "Is P &lt; NP or P &gt; NP?"))
    assertEquals(w.title, "Is P < NP or P > NP?")
    assertEquals(w.normalizedTitle, "is p np or p np")
  }

  // Repair 04 step 6 regression cases for escaped angle brackets (m1). Every word between escaped
  // brackets survives in normalizedTitle, whatever the spacing, nesting, or numeric form of the
  // escape; the title keeps the decoded text verbatim. Documented limit (`Titles.stripMarkup`): a
  // decoded escape that is a well-formed tag of a listed markup element (`&lt;i&gt;`) cannot be
  // told from real markup; only that tag, never a surrounding word, is lost.
  test("escaped angle brackets: no word between them is lost, in any spacing or escape form") {
    val cases = Vector(
      ("journals/adv/EscTight20", "P&lt;NP or P&gt;NP", "P<NP or P>NP", "p np or p np"),
      ("journals/adv/EscNum20", "a &#60; b &#x3E; c", "a < b > c", "a b c"),
      ("journals/adv/EscArrow20", "x &lt;-&gt; y &lt;= z", "x <-> y <= z", "x y z"),
      (
        "journals/adv/EscAttrLike20",
        "The &lt;a href=\"x\"&gt;link&lt;/a&gt; element",
        "The <a href=\"x\">link</a> element",
        "the a href x link a element"
      ),
      (
        "journals/adv/EscGeneric20",
        "List&lt;Map&lt;K, V&gt;&gt; in Java",
        "List<Map<K, V>> in Java",
        "list map k v in java"
      ),
      (
        "journals/adv/EscMixed20",
        "H<sub>2</sub>O &lt; CO<sub>2</sub> &gt; N<sub>2</sub>",
        "H2O < CO2 > N2",
        "h2o co2 n2"
      ),
      (
        "journals/adv/EscListed20",
        "Using &lt;i&gt;italic&lt;/i&gt; tags",
        "Using <i>italic</i> tags",
        "using italic tags"
      )
    )
    cases.foreach { (key, xmlTitle, title, normalized) =>
      val w = accepted(article(key, xmlTitle))
      assertEquals(w.title, title, key)
      assertEquals(w.normalizedTitle, normalized, key)
    }
  }

  test("J01: escaped angle brackets in titles reach work-v2 output with every word kept") {
    val root = workDir("xml-escaped-j01")
    val file = write(
      root.resolve("escaped.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          article("journals/adv/EscJob20", "Is P &lt; NP or P &gt; NP?"),
          article("journals/adv/EscJob21", "List&lt;Map&lt;K, V&gt;&gt; in Java")
        )
      )
    )
    val r = runJ01(root, settings(), file)
    val works = records[WorkRecord](r.c, new HPath(r.dir, OutputNames.Works))
    assertEquals(
      works.map(w => w.sourceRecordId -> w.normalizedTitle).sorted,
      Vector(
        "journals/adv/EscJob20" -> "is p np or p np",
        "journals/adv/EscJob21" -> "list map k v in java"
      )
    )
    assertEquals(r.result.counter(Counters.Rejected), 0L)
  }

  // ---- Repair 04 step 6: lexical regression cases (M1, M2, M3, split-size independence) ------

  /** Records interleaved with comments, processing instructions, and CDATA around them, and holding
    * comments and CDATA inside them; start tags with `>` and `/>` inside quoted attribute values;
    * self-closing records with attributes; end tags with spaces, tabs, and newlines before `>`.
    * Every "Ghost" key appears only inside a comment, PI, or CDATA section and must never become a
    * record.
    */
  private val lexicalRecords = Vector(
    "<!-- leading: <article key=\"journals/lex/GhostLead\"><title>x</title></article> -->",
    "<?scholarchain-pi <article key=\"journals/lex/GhostPi\"> ?>",
    "<![CDATA[ <article key=\"journals/lex/GhostCdata\"><title>t</title></article> ]]>",
    "<article mdate=\"2020-01-01\" key=\"journals/lex/Inside20\">" +
      "<!-- </article> <article key=\"journals/lex/GhostInner\"> -->" +
      "<author>Ann Lee</author><title>Before<!-- </title></article> -->After</title>" +
      "<year>2020</year></article>",
    "<article key=\"journals/lex/CdataInside20\"><author>Ann Lee</author>" +
      "<title><![CDATA[</article><article key=\"journals/lex/GhostCdata2\">]]> kept</title>" +
      "<year>2020</year></article>",
    "<!-- between: </article> <inproceedings key=\"conf/lex/GhostBetween\"> -->",
    "<article mdate=\"2020-01-01\" key=\"journals/lex/GtAttr20\" publtype=\"a>b\">" +
      "<author>Bo Kim</author><title>Greater-than in an attribute</title><year>2020</year></article>",
    "<article key='journals/lex/SlashAttr20' publtype='x/>y'><author>Bo Kim</author>" +
      "<title>Slash and greater-than in an attribute</title><year>2020</year></article>",
    "<article key=\"journals/lex/EndSlash20\" publtype=\"ends/\"><author>Bo Kim</author>" +
      "<title>Attribute value ending in a slash</title><year>2020</year></article>",
    "<article mdate=\"2020-01-01\" key=\"journals/lex/Empty20\" publtype=\"a>b\" />",
    "<inproceedings\n  key=\"conf/lex/Empty21\"\n  publtype='x/>'\n/>",
    "<article key=\"journals/lex/EndWs20\"><author>Ann Lee</author><title>End tag spaced</title >" +
      "<year>2020</year></article\n\t>",
    "<inproceedings key=\"conf/lex/EndWs21\"><author>Bo Kim</author><title>Tabbed</title\t>" +
      "<year>2021</year><booktitle>LEX</booktitle></inproceedings   \n>",
    "<?scholarchain-pi </article> ?><!-- trailing: </dblp> <article key=\"journals/lex/GhostTrail\"> -->",
    article("journals/lex/Last20", "Last record"),
    "<!-- after the last record: <article key=\"journals/lex/GhostAfter\"></article> -->"
  )

  private val lexicalKeys = Vector(
    "journals/lex/Inside20",
    "journals/lex/CdataInside20",
    "journals/lex/GtAttr20",
    "journals/lex/SlashAttr20",
    "journals/lex/EndSlash20",
    "journals/lex/Empty20",
    "conf/lex/Empty21",
    "journals/lex/EndWs20",
    "conf/lex/EndWs21",
    "journals/lex/Last20"
  )

  private def lexicalFile(dir: java.nio.file.Path) =
    write(dir.resolve("lexical.xml"), dblpDoc("UTF-8", lexicalRecords))

  /** The first key attribute in a raw record (single or double quotes). In every lexical fixture
    * record the first key attribute is the one in the record's own start tag.
    */
  private def startTagKey(text: String): Option[String] =
    """\bkey\s*=\s*(?:"([^"]*)"|'([^']*)')""".r
      .findFirstMatchIn(text)
      .map(m => Option(m.group(1)).getOrElse(m.group(2)))

  test("lexical: comments, PIs, and CDATA around and inside records never create records") {
    val recs = readDblp(lexicalFile(workDir("xml-lexical")))
    assertEquals(
      recs.flatMap(r => startTagKey(r.text)),
      lexicalKeys,
      recs.map(_.text).mkString("\n")
    )
    assertEquals(recs.map(_.truncated), Vector.fill(lexicalKeys.size)(false))
    // Only the records whose own text holds a comment or CDATA mention a Ghost key.
    assertEquals(
      recs.filter(_.text.contains("Ghost")).flatMap(r => startTagKey(r.text)),
      Vector("journals/lex/Inside20", "journals/lex/CdataInside20")
    )
    // Self-closing records with attributes are exactly their own start tag.
    assertEquals(
      recs.filter(_.text.contains("Empty")).map(_.text),
      Vector(
        "<article mdate=\"2020-01-01\" key=\"journals/lex/Empty20\" publtype=\"a>b\" />",
        "<inproceedings\n  key=\"conf/lex/Empty21\"\n  publtype='x/>'\n/>"
      )
    )
    // A record whose end tag has whitespace before `>` ends at that `>`.
    assert(recs.exists(_.text.endsWith("</article\n\t>")), "EndWs20 end tag not kept whole")
    assert(recs.exists(_.text.endsWith("</inproceedings   \n>")), "EndWs21 end tag not kept whole")
  }

  test("lexical: the records are read identically at every split size") {
    val file = lexicalFile(workDir("xml-lexical-splits"))
    val whole = readDblp(file)
    assertEquals(whole.size, lexicalKeys.size)
    val size = Files.size(file)
    (1L to size).foreach(s => assertEquals(readDblp(file, s), whole, s"split size $s"))
  }

  test("lexical J01: comments and CDATA are not text; attribute '>' and spaced end tags parse") {
    val root = workDir("xml-lexical-j01")
    val r = runJ01(root, settings(), lexicalFile(root))
    val works = records[WorkRecord](r.c, new HPath(r.dir, OutputNames.Works))
    val byKey = works.map(w => w.sourceRecordId -> w).toMap
    val rej = rejects(r.c, r.dir)
    assertEquals(
      works.map(_.sourceRecordId).sorted,
      Vector(
        "conf/lex/EndWs21",
        "journals/lex/CdataInside20",
        "journals/lex/EndSlash20",
        "journals/lex/EndWs20",
        "journals/lex/GtAttr20",
        "journals/lex/Inside20",
        "journals/lex/Last20",
        "journals/lex/SlashAttr20"
      )
    )
    // A comment inside an element is not text; the words on both sides join.
    assertEquals(byKey("journals/lex/Inside20").title, "BeforeAfter")
    // CDATA inside a title is kept verbatim, markup characters included.
    assertEquals(
      byKey("journals/lex/CdataInside20").title,
      "</article><article key=\"journals/lex/GhostCdata2\"> kept"
    )
    assertEquals(byKey("journals/lex/EndWs20").title, "End tag spaced")
    assertEquals(byKey("conf/lex/EndWs21").title, "Tabbed")
    assertEquals(byKey("journals/lex/GtAttr20").title, "Greater-than in an attribute")
    // The two self-closing records have keys but no title: rejected by key, never swallowing.
    assertEquals(
      rej.map(x => (x.sourceRecordKey, x.reasonCode)).sortBy(_._1.toString),
      Vector(
        (Some("conf/lex/Empty21"), RejectReason.MISSING_REQUIRED_FIELD),
        (Some("journals/lex/Empty20"), RejectReason.MISSING_REQUIRED_FIELD)
      )
    )
    assert(!works.exists(_.sourceRecordId.contains("Ghost")))
    assertEquals(r.result.counter(Counters.Input), lexicalKeys.size.toLong)
    assertEquals(r.result.counter(Counters.Rejected), 2L)
    assertEquals(works.size.toLong + rej.size, lexicalKeys.size.toLong)
  }

  test("lexical J01: output, rejects, and counters are independent of split size and reducers") {
    val base = workDir("xml-lexical-j01-whole")
    val ref = runJ01(base, settings(reducers = 1), lexicalFile(base))
    val refDigests = OutputDigest.digests(ref.c, new HPath(base.toString))
    assert(refDigests.nonEmpty)
    for (split, reducers) <- Vector(1L -> 2, 64L -> 3, 301L -> 2, 1024L -> 4) do
      val dir = workDir(s"xml-lexical-j01-split$split")
      val r = runJ01(dir, settings(reducers = reducers), lexicalFile(dir), maxSplit = Some(split))
      assertEquals(
        OutputDigest.mismatches(refDigests, OutputDigest.digests(r.c, new HPath(dir.toString))),
        Vector.empty,
        s"split $split"
      )
      assertEquals(
        r.result.counters(Counters.Group),
        ref.result.counters(Counters.Group),
        s"split $split"
      )
      assertEquals(
        r.result.counters.getOrElse(Counters.DetailGroup, Map.empty),
        ref.result.counters.getOrElse(Counters.DetailGroup, Map.empty),
        s"split $split"
      )
  }
