package scholarchain.tests.adversarial

import java.util.Locale

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.entityresolution.blocking.{BlockingKey, BlockingKeys, WorkBlockingInput}
import scholarchain.entityresolution.names.Names
import scholarchain.hadoop.common.{Counters, InputMode, InputSpec, OutputNames, Rejects, Stage}
import scholarchain.hadoop.sources.SourceTags

/** Adversarial Unicode (Phase 4 step 4): combining characters (NFC versus NFD), right-to-left text
  * and bidirectional controls, the Turkish dotted and dotless i (also under Turkish and Azerbaijani
  * default locales), supplementary-plane characters in reject excerpts, and Unicode whitespace
  * inside an identifier. Behaviour under test: J01, J02, J03, J05, J06 (`hadoop-engineer`), which
  * call the `entityResolution` name and title functions (`entity-resolution-engineer`) and the
  * `core` contracts (`domain-engineer`). Every non-ASCII character is written by code point.
  */
class UnicodeAdversarialSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val eAcute = cps(0x00e9) // precomposed e with acute
  private val iAcute = cps(0x00ed) // precomposed i with acute
  private val combAcute = cps(0x0301) // COMBINING ACUTE ACCENT

  private val nfcName = s"Jos$eAcute Garc${iAcute}a"
  private val nfdName = s"Jose$combAcute Garci${combAcute}a"
  private val nfcTitle = s"Caf$eAcute R${eAcute}sum$eAcute Networks"
  private val nfdTitle = s"Cafe$combAcute Re${combAcute}sume$combAcute Networks"

  test("the NFC and NFD fixtures really differ in their code points") {
    assertNotEquals(nfcName, nfdName)
    assertEquals(nfdName.length, nfcName.length + 2)
    assertEquals(java.text.Normalizer.normalize(nfdName, java.text.Normalizer.Form.NFC), nfcName)
  }

  test("NFC and NFD spellings normalize to the same name, title, and blocking keys; raw kept") {
    val a = accepted(article("journals/uni/Nfc20", nfcTitle, Seq(nfcName)))
    val b = accepted(article("journals/uni/Nfd20", nfdTitle, Seq(nfdName)))
    assertEquals(a.authors.head.rawName, nfcName)
    assertEquals(b.authors.head.rawName, nfdName, "the raw spelling is preserved verbatim")
    assertEquals(a.authors.head.normalizedName, "jose garcia")
    assertEquals(b.authors.head.normalizedName, "jose garcia")
    assertEquals(a.normalizedTitle, "cafe resume networks")
    assertEquals(b.normalizedTitle, "cafe resume networks")
    assertEquals(Names.nameKey(nfdName), Some("garcia|j"))
    assertEquals(Names.nameKey(nfdName), Names.nameKey(nfcName))
    val policy = settings().blockingPolicy.toOption.get
    def keys(w: WorkRecord) =
      BlockingKeys.work(
        WorkBlockingInput(w.title, w.year, w.venueId, w.doi, w.arxivId, None),
        policy
      )
    assertEquals(keys(a).primary, keys(b).primary)
    assertEquals(keys(a).refinements, keys(b).refinements)
  }

  // Hebrew "torat ha-grafim" (graph theory), Arabic "shabakat" (networks), Arabic and Hebrew names.
  private val hebrewTitle =
    cps(0x05ea, 0x05d5, 0x05e8, 0x05ea, 0x20, 0x05d4, 0x05d2, 0x05e8, 0x05e4, 0x05d9, 0x05dd)
  private val arabicWord = cps(0x0634, 0x0628, 0x0643, 0x0627, 0x062a)
  private val arabicName =
    cps(0x0645, 0x062d, 0x0645, 0x062f, 0x20, 0x0627, 0x0644, 0x0639, 0x0644, 0x064a)
  private val hebrewName = cps(0x05d3, 0x05d5, 0x05d3, 0x20, 0x05db, 0x05d4, 0x05df)
  private val rle = cps(0x202b) // RIGHT-TO-LEFT EMBEDDING
  private val pdf = cps(0x202c) // POP DIRECTIONAL FORMATTING
  private val rlm = cps(0x200f) // RIGHT-TO-LEFT MARK
  private val rlo = cps(0x202e) // RIGHT-TO-LEFT OVERRIDE

  test("right-to-left names and titles keep their letters; bidi controls are not content") {
    val w = accepted(
      article(
        "journals/uni/Rtl20",
        s"$rle$hebrewTitle$pdf and $arabicWord",
        Seq(arabicName, s"$rlm$hebrewName")
      )
    )
    assertEquals(w.authors.map(_.rawName), Vector(arabicName, s"$rlm$hebrewName"))
    assertEquals(w.authors.map(_.normalizedName), Vector(arabicName, hebrewName))
    assertEquals(w.normalizedTitle, s"$hebrewTitle and $arabicWord")
    // Family name is the last token; the initial is its first code point.
    assertEquals(
      Names.nameKey(arabicName),
      Some(cps(0x0627, 0x0644, 0x0639, 0x0644, 0x064a) + "|" + cps(0x0645))
    )
    // The right-to-left mark does not change the name key.
    assertEquals(Names.nameKey(s"$rlm$hebrewName"), Names.nameKey(hebrewName))
    // A title made only of bidi controls is not a title: the record is rejected, never accepted
    // with a blank normalized title.
    val r = rejected(article("journals/uni/BidiOnly20", s"$rlo$rlm$pdf"))
    assert(
      Set(RejectReason.MISSING_REQUIRED_FIELD, RejectReason.CONTRACT_VALIDATION_FAILED)
        .contains(r.reject.reasonCode),
      r.reject.toString
    )
  }

  private val dottedCapitalI = cps(0x0130) // LATIN CAPITAL LETTER I WITH DOT ABOVE
  private val dotlessI = cps(0x0131) // LATIN SMALL LETTER DOTLESS I
  private val combDotAbove = cps(0x0307) // COMBINING DOT ABOVE
  private val sCedilla = cps(0x015f)
  private val uDiaeresisCapital = cps(0x00dc)

  private val turkish = Vector(
    s"${dottedCapitalI}smail Y${dotlessI}lmaz",
    "ISMAIL YILMAZ",
    "ismail yilmaz",
    s"I${combDotAbove}smail Yi${combDotAbove}lmaz"
  )

  test("Turkish dotted and dotless i fold to the same name and key, whatever the locale") {
    def check(label: String): Unit =
      val w = accepted(
        article(
          "journals/uni/Tr20",
          s"${dottedCapitalI}stanbul'da I$sCedilla${dotlessI}k",
          turkish
        )
      )
      assertEquals(w.authors.map(_.normalizedName), Vector.fill(4)("ismail yilmaz"), label)
      assertEquals(w.normalizedTitle, "istanbulda isik", label)
      assertEquals(turkish.map(Names.nameKey).distinct, Vector(Some("yilmaz|i")), label)
      assertEquals(
        Names.normalizedName(s"I$sCedilla${dotlessI}k ${uDiaeresisCapital}nal"),
        "isik unal",
        label
      )
    val previous = Locale.getDefault
    try
      check("default locale")
      Locale.setDefault(Locale.forLanguageTag("tr-TR"))
      check("tr-TR")
      Locale.setDefault(Locale.forLanguageTag("az-AZ"))
      check("az-AZ")
    finally Locale.setDefault(previous)
  }

  test("J01 to J06: NFC and NFD spellings of one person and one title meet as candidates") {
    val root = workDir("unicode-pipeline")
    val file = write(
      root.resolve("unicode.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          article("journals/uni/Nfc20", nfcTitle, Seq(nfcName, "Ann Lee")),
          article("journals/uni/Nfd20", nfdTitle, Seq(nfdName, "Ann Lee")),
          article(
            "journals/uni/Tr20",
            s"Graph ${dottedCapitalI}ndexing",
            Seq(turkish(0), "Bo Kim")
          ),
          article("journals/uni/Tr21", "Graph Indexing Revisited", Seq(turkish(1), "Bo Kim"))
        )
      )
    )
    val s = settings()
    val r01 = runJ01(root, s, file)
    assertEquals(r01.result.counter(Counters.Rejected), 0L)
    runJ05(root, s)
    val r06 = runJ06(root, s)
    val cands = records[MatchCandidate](r06.c, new HPath(r06.dir, OutputNames.Candidates))
    val researcherPairs =
      cands
        .filter(_.entityKind == MatchEntityKind.RESEARCHER)
        .map(c => Set(c.sourceId, c.targetId))
    val nfc = MentionId.of(SourceType.DBLP, "journals/uni/Nfc20", 0)
    val nfd = MentionId.of(SourceType.DBLP, "journals/uni/Nfd20", 0)
    assert(
      researcherPairs.contains(Set(nfc, nfd)),
      s"NFC/NFD Garcia pair missing: $researcherPairs"
    )
    val tr0 = MentionId.of(SourceType.DBLP, "journals/uni/Tr20", 0)
    val tr1 = MentionId.of(SourceType.DBLP, "journals/uni/Tr21", 0)
    assert(
      researcherPairs.contains(Set(tr0, tr1)),
      s"Turkish Yilmaz pair missing: $researcherPairs"
    )
    val workPairs = cands
      .filter(_.entityKind == MatchEntityKind.WORK)
      .map(c => c.provenance.sources.map(_.sourceRecordId).toSet)
    assert(
      workPairs.contains(Set("journals/uni/Nfc20", "journals/uni/Nfd20")),
      s"NFC/NFD title pair missing: $workPairs"
    )
  }

  private val mathDoubleStruckA = cps(0x1d538) // supplementary plane: two UTF-16 chars each
  private val grinningFace = cps(0x1f600)

  // Regression for review finding M4 (owner: hadoop-engineer; fixed in Phase 4 repair 04 step 4,
  // Rejects.fitChars cuts to the UTF-16 limit). Before the fix the excerpt was cut to 256 code
  // points, but `core` RejectRecord validation limits it to 256 UTF-16 chars, so a raw record of
  // supplementary-plane characters yielded an invalid reject.
  test("a reject excerpt of supplementary-plane characters is a valid reject-v1 record") {
    val raw = "{\"title\": \"" + mathDoubleStruckA * 300 + "\"" // no closing brace
    val r = Rejects.record(
      Stage.J02.stageId,
      SourceType.OPENALEX,
      None,
      Some("works.jsonl"),
      Some(0L),
      RejectReason.MALFORMED_JSON,
      "unexpected end of input",
      Some(raw),
      runId,
      snapshot
    )
    assert(Wire.encode(r).isRight, Wire.encode(r).left.toOption.map(_.map(_.message)).toString)
    assert(r.excerpt.exists(_.length <= RejectRecord.MaxExcerptLength))
  }

  // Regression for review finding M4 (owner: hadoop-engineer; fixed in Phase 4 repair 04 step 4).
  // Before the fix a malformed OpenAlex line of supplementary-plane characters made J02 fail
  // ("Hadoop job failed") instead of reaching the reject output.
  test(
    "J02: a malformed JSON line of supplementary-plane characters reaches the reject output"
  ) {
    val root = workDir("unicode-astral")
    val file = write(
      root.resolve("in/works.jsonl"),
      "{\"id\": \"https://openalex.org/W1\", \"title\": \"" + grinningFace * 200 + "\n" +
        "{\"id\": \"https://openalex.org/W2\", \"title\": \"Fine\"}\n"
    )
    val r = runJ02(
      root,
      settings(),
      Vector(
        InputSpec(
          SourceTags.OpenAlexWorks,
          file.toString,
          InputMode.LINES,
          Some(SourceType.OPENALEX),
          "s"
        )
      )
    )
    val rej = rejects(r.c, r.dir)
    assertEquals(rej.map(_.reasonCode), Vector(RejectReason.MALFORMED_JSON))
    assertEquals(rej.head.byteOffset, Some(0L))
    assertEquals(r.result.counter(Counters.Accepted), 1L)
  }

  // ---- Repair 04 step 6: reject excerpts and details of emoji (M4 regression cases) ----------

  private val zwj = cps(0x200d)
  // MAN, ZWJ, WOMAN, ZWJ, GIRL, ZWJ, BOY: one grapheme cluster, 7 code points, 11 UTF-16 chars.
  private val family = cps(0x1f468) + zwj + cps(0x1f469) + zwj + cps(0x1f467) + zwj + cps(0x1f466)
  // REGIONAL INDICATOR D, E: one flag, 4 UTF-16 chars.
  private val flag = cps(0x1f1e9, 0x1f1ea)
  // THUMBS UP with a skin-tone modifier: one cluster, 4 UTF-16 chars.
  private val thumbs = cps(0x1f44d, 0x1f3fd)
  // HEAVY BLACK HEART with VARIATION SELECTOR-16: one cluster, 2 UTF-16 chars.
  private val heart = cps(0x2764, 0xfe0f)

  /** A cluster-sized unit of `unit.length` chars repeated: the excerpt must be the longest prefix
    * made of whole units that fits in `RejectRecord.MaxExcerptLength` UTF-16 chars.
    */
  private def checkExcerpt(label: String, prefix: String, unit: String, repeat: Int): Unit =
    val raw = prefix + unit * repeat
    val r = Rejects.record(
      Stage.J02.stageId,
      SourceType.OPENALEX,
      None,
      Some("works.jsonl"),
      Some(0L),
      RejectReason.MALFORMED_JSON,
      "unexpected end of input",
      Some(raw),
      runId,
      snapshot
    )
    assert(Wire.encode(r).isRight, s"$label: ${Wire.encode(r).left.toOption.map(_.map(_.message))}")
    val ex = r.excerpt.getOrElse(fail(s"$label: no excerpt"))
    val max = RejectRecord.MaxExcerptLength
    val units = (max - prefix.length) / unit.length
    assertEquals(ex, prefix + unit * units, label)
    assert(ex.length <= max, label)
    assert(raw.startsWith(ex), label)
    assert(!Character.isHighSurrogate(ex.last), s"$label: ends inside a surrogate pair")
    assert(!ex.endsWith(zwj), s"$label: ends on a zero-width joiner")

  test("a reject excerpt of emoji is the longest prefix of whole emoji within the UTF-16 limit") {
    checkExcerpt("flags", "", flag, 100)
    checkExcerpt("flags after a letter", "x", flag, 100)
    checkExcerpt("emoji presentation hearts", "a", heart, 200)
    checkExcerpt("grinning faces after a letter", "a", grinningFace, 200)
    // Sequences whose cluster continues into a supplementary code point straddling the limit
    // only where the cut falls between whole sequences (see the DEFECT tests below).
    checkExcerpt("ZWJ family, cut between sequences", "xxx", family, 30)
    checkExcerpt("skin-tone thumbs, cut between sequences", "", thumbs, 100)
  }

  // DEFECT (owner: hadoop-engineer, `Rejects.fitChars` in
  // modules/hadoop/src/main/scala/scholarchain/hadoop/common/IO.scala). fitChars looks for the last
  // grapheme boundary in `s.substring(0, max + 1)`. When the char at index `max` is the high
  // surrogate of a supplementary code point that continues the cluster (the next emoji after a ZWJ,
  // or a skin-tone modifier), the substring ends in a lone high surrogate, so JDK `\X` sees a
  // cluster boundary before it and the cut falls inside the emoji sequence. Observed: the excerpt of
  // 30 ZWJ families is 23 families plus MAN and ZWJ (256 chars, ending on U+200D), not 23 families
  // (253 chars). The reject is still a valid reject-v1 record; only the documented "an emoji
  // sequence is never cut" guarantee of `fitChars` fails. JDK 17.0.21 `\X` treats a whole family
  // as one cluster (probe in Phase 4 repair 04 step 6). A cut is wrong only when the limit falls
  // on the high surrogate of a code point that continues a cluster; the cases above that pass put
  // the limit between whole sequences. Each straddling case is its own `.fail` test, so each must
  // fail on its own; when `fitChars` is fixed they fail as "expected failure but test passed" and
  // become normal tests.
  test("a reject excerpt never cuts a ZWJ sequence at the limit") {
    checkExcerpt("ZWJ family", "", family, 30)
  }

  // 5 + 22 * 11 = 247; the 23rd family's BOY starts at index 256 (after MAN ZWJ WOMAN ZWJ GIRL ZWJ).
  test("a reject excerpt after five letters never cuts a ZWJ sequence at the limit") {
    checkExcerpt("ZWJ family after five letters", "xxxxx", family, 30)
  }

  // 8 + 22 * 11 = 250; the 23rd family's GIRL starts at index 256.
  test("a reject excerpt after eight letters never cuts a ZWJ sequence at the limit") {
    checkExcerpt("ZWJ family after eight letters", "xxxxxxxx", family, 30)
  }

  test("a reject excerpt never separates an emoji from its skin-tone modifier") {
    checkExcerpt("skin-tone thumbs after two letters", "ab", thumbs, 100)
  }

  test("a raw record of exactly the limit in emoji is kept whole; one char more is cut") {
    val max = RejectRecord.MaxExcerptLength
    def excerpt(raw: String) =
      Rejects
        .record(
          Stage.J01.stageId,
          SourceType.DBLP,
          Some("journals/uni/Emoji20"),
          None,
          Some(0L),
          RejectReason.MALFORMED_XML,
          "d",
          Some(raw),
          runId,
          snapshot
        )
        .excerpt
    val exact = grinningFace * (max / 2)
    assertEquals(exact.length, max)
    assertEquals(excerpt(exact), Some(exact))
    // One more ASCII char before: the last face straddles the limit and is dropped whole.
    assertEquals(excerpt("a" + exact), Some("a" + grinningFace * (max / 2 - 1)))
  }

  /** The detail of a reject whose detail text is `prefix + unit * repeat`: bounded to
    * `RejectRecord.MaxDetailLength` UTF-16 chars with a trailing "...", and the part before "..."
    * must be the prefix followed by whole units only.
    */
  private def checkDetail(label: String, prefix: String, unit: String, repeat: Int): Unit =
    val r = Rejects.record(
      Stage.J02.stageId,
      SourceType.CROSSREF,
      Some("10.5555/emoji"),
      None,
      None,
      RejectReason.CONTRACT_VALIDATION_FAILED,
      prefix + unit * repeat,
      None,
      runId,
      snapshot
    )
    assert(Wire.encode(r).isRight, Wire.encode(r).left.toOption.map(_.map(_.message)).toString)
    assert(r.detail.length <= RejectRecord.MaxDetailLength, s"$label: ${r.detail.length}")
    assert(r.detail.endsWith("..."), s"$label: ${r.detail.takeRight(20)}")
    val body = r.detail.dropRight(3)
    assert(body.startsWith(prefix) && body.length > prefix.length, label)
    val rest = body.drop(prefix.length)
    assertEquals(rest.length % unit.length, 0, s"$label: the detail cuts inside an emoji")
    assertEquals(rest, unit * (rest.length / unit.length), label)

  test("a reject detail of emoji is bounded in UTF-16 chars and keeps whole emoji") {
    checkDetail("grinning faces", "", grinningFace, 400)
    checkDetail("flags after a letter", "a", flag, 200)
    // 3 + 46 * 11 = 509 chars before "...": the cut falls between two ZWJ sequences.
    checkDetail("ZWJ family, cut between sequences", "abc", family, 100)
  }

  // DEFECT (owner: hadoop-engineer, `Rejects.fitChars`; same cause as the excerpt DEFECT above).
  // Observed: the detail of 100 ZWJ families keeps 46 families plus MAN and ZWJ before "...".
  test("a reject detail never cuts a ZWJ sequence at the limit") {
    checkDetail("ZWJ family", "", family, 100)
  }

  /** Runs J02 over one malformed OpenAlex line `head + family * 40 + flag * 40` (no closing quote
    * or brace) and one good line; returns the single reject's excerpt after checking the reject.
    */
  private def j02EmojiExcerpt(name: String, head: String): String =
    val root = workDir(name)
    val file = write(
      root.resolve("in/works.jsonl"),
      head + family * 40 + flag * 40 + "\n" +
        "{\"id\": \"https://openalex.org/W2\", \"title\": \"Fine\"}\n"
    )
    val r = runJ02(
      root,
      settings(),
      Vector(
        InputSpec(
          SourceTags.OpenAlexWorks,
          file.toString,
          InputMode.LINES,
          Some(SourceType.OPENALEX),
          "s"
        )
      )
    )
    val rej = rejects(r.c, r.dir)
    assertEquals(rej.map(_.reasonCode), Vector(RejectReason.MALFORMED_JSON))
    val ex = rej.head.excerpt.getOrElse(fail("no excerpt"))
    assert(ex.length <= RejectRecord.MaxExcerptLength)
    assert(!Character.isHighSurrogate(ex.last), ex.takeRight(12))
    assert(ex.startsWith(head), ex.take(60))
    assertEquals(rej.head.rawHash.map(_.startsWith("sha256:")), Some(true))
    assertEquals(r.result.counter(Counters.Accepted), 1L)
    assertEquals(r.result.counter("REJECTS_FALLBACK_ENCODED", Counters.DetailGroup), 0L)
    ex

  test(
    "J02: a malformed line of ZWJ emoji and flags reaches the reject output with a valid excerpt"
  ) {
    // 47 chars of head + 19 * 11 = 256: the limit falls between two ZWJ sequences.
    val head = "{\"id\": \"https://openalex.org/W1\", \"title\": \"abc"
    assertEquals(head.length, 47)
    assertEquals(j02EmojiExcerpt("unicode-emoji-j02", head), head + family * 19)
  }

  // DEFECT (owner: hadoop-engineer, `Rejects.fitChars`; same cause as the excerpt DEFECT above).
  // With a 44-char head the limit falls after MAN and ZWJ of the 20th family: the J02 reject
  // excerpt ends on U+200D, inside the emoji sequence.
  test("J02: a reject excerpt of ZWJ emoji never ends inside an emoji sequence") {
    val head = "{\"id\": \"https://openalex.org/W1\", \"title\": \""
    val ex = j02EmojiExcerpt("unicode-emoji-j02-straddle", head)
    assertEquals(ex, head + family * 19)
  }

  private val emSpace = cps(0x2003) // EM SPACE: Character.isWhitespace, but not regex \s

  // Repair 04 step 6 regression case for D1: every kind of Unicode space or invisible separator in
  // a DOI. The record is never lost (accepted or rejected), no work ID or DOI holds such a
  // character, and J03 and J05 complete with every key readable and no unparseable-key reject.
  test("a DOI with any Unicode space or invisible separator never reaches a work ID or key") {
    val spaces = Vector(
      0x00a0, // NO-BREAK SPACE (Zs; not Character.isWhitespace)
      0x2003, // EM SPACE
      0x2028, // LINE SEPARATOR (Zl)
      0x2029, // PARAGRAPH SEPARATOR (Zp)
      0x3000, // IDEOGRAPHIC SPACE
      0x202f, // NARROW NO-BREAK SPACE
      0x1680, // OGHAM SPACE MARK
      0x0085, // NEXT LINE (Cc)
      0x200b, // ZERO WIDTH SPACE (Cf)
      0xfeff, // ZERO WIDTH NO-BREAK SPACE (Cf)
      0x180e // MONGOLIAN VOWEL SEPARATOR (Cf)
    )
    val root = workDir("unicode-doi-spaces")
    val recs = spaces.map { cp =>
      article(
        f"journals/uni/DoiSp$cp%04x",
        f"DOI with U+$cp%04X",
        extra = f"<ee>https://doi.org/10.5555/sp&#x$cp%x;ace</ee>"
      )
    } :+ article(
      "journals/uni/DoiPlain",
      "Plain DOI",
      extra = "<ee>https://doi.org/10.5555/sp</ee>"
    )
    val file = write(root.resolve("doi.xml"), dblpDoc("UTF-8", recs))
    val s = settings()
    val r01 = runJ01(root, s, file)
    val works = records[WorkRecord](r01.c, new HPath(r01.dir, OutputNames.Works))
    val rej = rejects(r01.c, r01.dir)
    assertEquals(works.size.toLong + rej.size, recs.size.toLong, "a record was lost")
    val bad = spaces.map(cp => new String(Character.toChars(cp))).toSet
    def clean(s: String) = !bad.exists(s.contains) && !s.exists(Character.isWhitespace)
    works.foreach { w =>
      assert(clean(w.workId), w.workId)
      w.doi.foreach(d => assert(clean(d), s"${w.sourceRecordId}: doi $d"))
    }
    assertEquals(
      works.find(_.sourceRecordId == "journals/uni/DoiPlain").flatMap(_.doi),
      Some("10.5555/sp")
    )
    val r03 = runJ03(root, s)
    val r05 = runJ05(root, s)
    for r <- Vector(r03, r05) do
      assertEquals(r.result.counter("UNPARSEABLE_BLOCKING_KEYS", Counters.DetailGroup), 0L)
      assertEquals(r.result.counter("UNREADABLE_KEY_GROUPS", Counters.DetailGroup), 0L)
      assertEquals(r.result.counter(Counters.Rejected), 0L)
    val indexKeys = lines(r03.c, new HPath(r03.dir, OutputNames.ExactIndex))
      .map(l => ujson.read(l)("key").str)
    indexKeys.foreach(k => assert(BlockingKey.parse(k).isRight, k))
    val blockKeys = lines(r05.c, new HPath(r05.dir, OutputNames.Blocks))
      .map(l => ujson.read(l)("key").str)
    blockKeys.foreach(k => assert(BlockingKey.parse(k).isRight, k))
  }

  // Regression for review finding D1 (owner: domain-engineer; fixed in Phase 4 repair 04 step 1,
  // the `core` DOI work-ID format now rejects Unicode whitespace, control, and format characters).
  // Before the fix, a DOI ee link with an em space was accepted by J01, and its exact key then made
  // J03 fail. This test no longer reaches the J03 throw path of finding M5 (hadoop-engineer), because
  // no work ID with whitespace now reaches J03.
  test(
    "a DOI containing a Unicode space never yields a work ID with whitespace or crashes J03"
  ) {
    val root = workDir("unicode-doi-space")
    val file = write(
      root.resolve("doi.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          article(
            "journals/uni/DoiSpace20",
            "Em space in a DOI",
            extra = s"<ee>https://doi.org/10.5555/uni${emSpace}space</ee>"
          ),
          article(
            "journals/uni/DoiOk20",
            "Plain DOI",
            extra = "<ee>https://doi.org/10.5555/uni.ok</ee>"
          )
        )
      )
    )
    val s = settings()
    val r01 = runJ01(root, s, file)
    val works = records[WorkRecord](r01.c, new HPath(r01.dir, OutputNames.Works))
    assert(
      works.forall(w => !w.workId.exists(Character.isWhitespace)),
      works.map(_.workId).toString
    )
    val r03 = runJ03(root, s)
    assert(!r03.result.skipped)
  }
