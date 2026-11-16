package scholarchain.core

import java.util.Locale

import scholarchain.core.TestData.*
import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators

class StableIdsSuite extends munit.FunSuite:

  test("every hashed ID formula matches its independently computed golden value") {
    assertEquals(
      ResearcherId.scholarChainIdentity("sc-id-v1", "dblp:homepages/example/1"),
      Right(R2)
    )
    assertEquals(MentionId.of(SourceType.DBLP, DblpKey, 0), Mention0)
    assertEquals(MentionId.of(SourceType.DBLP, DblpKey, 1), Mention1)
    assertEquals(MentionId.of(SourceType.DBLP, DblpKey, 2), Mention2)
    assertEquals(CoauthorEdgeId.of(R1, R2, Window, GraphPolicy), Right(EdgeId))
    assertEquals(TextHash.of(ExcerptText), ExcerptHash)
    assertEquals(ChunkId.of(WorkDoi, Snapshot, "abstract", Some(0), ExcerptText), ChunkIdValue)
    assertEquals(ChunkId.of(WorkDoi, Snapshot, "abstract", None, ExcerptText), ChunkIdNoOrdinal)
    assertEquals(
      EvidenceId.of(EvidenceType.TEXT_CHUNK, Vector(WorkDoi, ChunkIdValue), Snapshot, ExcerptHash),
      EvidenceIdValue
    )
    assertEquals(
      GraphEdgeId.of(
        EdgeType.COAUTHORED_WITH,
        R1,
        R2,
        GraphPolicy,
        Vector(WorkDoi, "dblp:conf/example/Example2023")
      ),
      Right(GraphEdgeIdValue)
    )
    assertEquals(RunId.of(runInputs, 1), Right(RunIdValue))
    assertEquals(RunId.of(runInputs, 2), Right(RunIdAttempt2))
    assertEquals(EvidenceBundleId.of(QueryId, Vector(EvidenceIdValue)), EvidenceBundleIdValue)
  }

  test("hash framing is unambiguous: moving a boundary between components changes the hash") {
    assertNotEquals(StableHash.hash("t", Seq("ab", "c")), StableHash.hash("t", Seq("a", "bc")))
    assertNotEquals(StableHash.hash("t", Seq("a", "")), StableHash.hash("t", Seq("a")))
    assertNotEquals(StableHash.hash("t1", Seq("a")), StableHash.hash("t2", Seq("a")))
  }

  test("coauthor edge ID is independent of argument order and depends on window and policy") {
    assertEquals(CoauthorEdgeId.of(R2, R1, Window, GraphPolicy), Right(EdgeId))
    assertNotEquals(CoauthorEdgeId.of(R1, R2, TimeWindow(2016, 2020), GraphPolicy), Right(EdgeId))
    assertNotEquals(CoauthorEdgeId.of(R1, R2, Window, "graph-v2"), Right(EdgeId))
    assertEquals(CoauthorEdgeId.of(R1, R1, Window, GraphPolicy), Left(SelfPair("pair", R1)))
    assertEquals(
      CoauthorEdgeId.of(R1, R2, TimeWindow(2025, 2021), GraphPolicy),
      Left(InvalidTimeWindow("window", 2025, 2021))
    )
  }

  test("graph edge ID: undirected endpoints and evidence order do not matter; direction does") {
    val ev = Vector(WorkDoi, "dblp:conf/example/Example2023")
    assertEquals(
      GraphEdgeId.of(EdgeType.COAUTHORED_WITH, R2, R1, GraphPolicy, ev.reverse),
      Right(GraphEdgeIdValue)
    )
    val forward = GraphEdgeId.of(EdgeType.AUTHORED, R1, WorkDoi, GraphPolicy, ev)
    val backward = GraphEdgeId.of(EdgeType.AUTHORED, WorkDoi, R1, GraphPolicy, ev)
    assert(forward.isRight && backward.isRight)
    assertNotEquals(forward, backward)
    assertEquals(
      GraphEdgeId.of(EdgeType.AUTHORED, R1, R1, GraphPolicy, ev),
      Left(SelfPair("endpoints", R1))
    )
  }

  test("run ID depends only on run content and the explicit attempt, not on map order") {
    val reordered =
      runInputs.copy(parameters = Map("e" -> "5", "d" -> "4", "c" -> "3", "b" -> "2", "a" -> "1"))
    val sameContent =
      reordered.copy(parameters = Map("a" -> "1", "b" -> "2", "c" -> "3", "d" -> "4", "e" -> "5"))
    assertEquals(RunId.of(reordered, 1), RunId.of(sameContent, 1))
    assertEquals(RunId.of(runManifest.copy(runId = "other").inputs, 1), Right(RunIdValue))
    assertNotEquals(RunId.of(runInputs, 2), Right(RunIdValue))
    assertNotEquals(
      RunId.of(runInputs.copy(inputSnapshots = Map("dblp" -> "2026-12-01")), 1),
      Right(RunIdValue)
    )
  }

  test("run ID: the attempt is required and must be >= 1; a rerun with a new attempt differs") {
    assertEquals(RunId.of(runInputs, 0), Left(InvalidField("attempt", "must be >= 1")))
    assertEquals(RunId.of(runInputs, -1), Left(InvalidField("attempt", "must be >= 1")))
    assertEquals(RunManifest.create(runInputs, 1), Right(runManifest))
    val rerun = RunManifest.create(runInputs, 2).toOption.get
    assertEquals(rerun.attempt, 2)
    assertNotEquals(rerun.runId, runManifest.runId)
    assertEquals(rerun.inputs, runManifest.inputs)
    assert(RunManifest.create(runInputs, 0).isLeft)
  }

  /** Runs `body` with every default-locale category set to `locale`, then restores them. */
  private def withDefaultLocale[A](locale: Locale)(body: => A): A =
    val saved = Locale.getDefault
    val savedDisplay = Locale.getDefault(Locale.Category.DISPLAY)
    val savedFormat = Locale.getDefault(Locale.Category.FORMAT)
    Locale.setDefault(locale)
    try body
    finally
      Locale.setDefault(saved)
      Locale.setDefault(Locale.Category.DISPLAY, savedDisplay)
      Locale.setDefault(Locale.Category.FORMAT, savedFormat)

  /** Every stable-ID function on inputs whose case conversion differs under a Turkish locale. */
  private def idsUnderCurrentLocale(): Vector[Any] = Vector(
    WorkId.of(WorkNamespace.DOI, "10.1109/IGARSS52108.2023.10281729"),
    WorkId.of(WorkNamespace.DOI, "https://doi.org/10.5555/SCHOLARCHAIN.TEST.I0001"),
    WorkId.authoritative(Some("10.1109/IGARSS52108.2023.10281729"), None, None, None),
    WorkId.of(WorkNamespace.OPENALEX, "https://openalex.org/w4387803281"),
    WorkId.of(WorkNamespace.ARXIV, "arXiv:2101.00001v3"),
    WorkId.of(WorkNamespace.DBLP, DblpKey),
    ResearcherId.fromOrcid("https://orcid.org/0000-0002-1694-233x"),
    ResearcherId.fromOpenAlex("https://openalex.org/a5023888391"),
    ResearcherId.scholarChainIdentity("sc-id-v1", "dblp:homepages/example/1"),
    MentionId.of(SourceType.DBLP, DblpKey, 0),
    CoauthorEdgeId.of(R1, R2, Window, GraphPolicy),
    TextHash.of("ISTANBUL Iı İi"),
    ChunkId.of(WorkDoi, Snapshot, "abstract", Some(0), ExcerptText),
    EvidenceId.of(EvidenceType.TEXT_CHUNK, Vector(WorkDoi, ChunkIdValue), Snapshot, ExcerptHash),
    GraphEdgeId.of(EdgeType.COAUTHORED_WITH, R1, R2, GraphPolicy, Vector(WorkDoi)),
    EvidenceBundleId.of(QueryId, Vector(EvidenceIdValue)),
    RunId.of(runInputs, 1),
    // Phase 4 step 3d IDs (normalization uppercases with Locale.ROOT).
    SourceAuthorProfileId.of(SourceType.ORCID, "0000-0002-1694-233x"),
    SourceAuthorProfileId.of(SourceType.OPENALEX, "https://openalex.org/a5023888391"),
    WorkTextId.of(WorkDoi, WorkTextType.ABSTRACT, SourceType.OPENALEX, "W1", TextHash.of("Iı İi"))
  )

  test("stable IDs are identical under a Turkish default locale (M2)") {
    val original = Locale.getDefault
    val root = withDefaultLocale(Locale.ROOT)(idsUnderCurrentLocale())
    val turkish = withDefaultLocale(Locale.forLanguageTag("tr-TR"))(idsUnderCurrentLocale())
    assertEquals(turkish, root)
    // The reviewer's failure input: dotted capital I must lowercase to ASCII i, never to dotless ı.
    withDefaultLocale(Locale.forLanguageTag("tr-TR")) {
      assertEquals(
        WorkId.of(WorkNamespace.DOI, "10.1109/IGARSS52108.2023.10281729"),
        Right("doi:10.1109/igarss52108.2023.10281729")
      )
      assertEquals(
        ResearcherId.fromOrcid("0000-0002-1694-233x"),
        Right("orcid:0000-0002-1694-233X")
      )
      assertEquals(RunId.of(runInputs, 1), Right(RunIdValue))
      assertEquals(
        SourceAuthorProfileId.of(SourceType.OPENALEX, "https://openalex.org/a5023888391"),
        Right(ProfileOpenAlex)
      )
    }
    assertEquals(Locale.getDefault, original, "default locale restored")
  }

  test("ids are deterministic across repeated calls") {
    val a = (1 to 3).map(_ => ChunkId.of(WorkDoi, Snapshot, "abstract", Some(0), ExcerptText))
    assertEquals(a.distinct, Vector(ChunkIdValue))
  }

  test("work IDs: namespace plus normalized authoritative source ID") {
    assertEquals(
      WorkId.of(WorkNamespace.DOI, "https://doi.org/10.5555/SCHOLARCHAIN.Test.0001"),
      Right(WorkDoi)
    )
    assertEquals(WorkId.of(WorkNamespace.DOI, "doi:10.5555/scholarchain.test.0001"), Right(WorkDoi))
    assertEquals(WorkId.of(WorkNamespace.ARXIV, "arXiv:2101.00001v3"), Right("arxiv:2101.00001"))
    assertEquals(WorkId.of(WorkNamespace.DBLP, DblpKey), Right(s"dblp:$DblpKey"))
    assertEquals(
      WorkId.of(WorkNamespace.OPENALEX, "https://openalex.org/W4387803281"),
      Right("openalex:W4387803281")
    )
    assert(WorkId.of(WorkNamespace.DOI, "not-a-doi").isLeft)
    assert(WorkId.of(WorkNamespace.DBLP, "no slash key").isLeft)
    assert(WorkId.of(WorkNamespace.OPENALEX, "A123").isLeft)
  }

  /** The character with code point `c`, as a string (supplementary code points included). */
  private def cp(c: Int): String = new String(Character.toChars(c))

  /** Unicode whitespace, control, and format characters a DOI work ID must never contain (D1).
    * Written as code points so that the source shows exactly which character each case tests.
    */
  private val ForbiddenDoiCodePoints: Vector[(String, Int)] = Vector(
    "EM SPACE U+2003" -> 0x2003,
    "NO-BREAK SPACE U+00A0" -> 0x00a0,
    "CHARACTER TABULATION U+0009" -> 0x0009,
    "ZERO WIDTH SPACE U+200B" -> 0x200b,
    "SPACE U+0020" -> 0x0020,
    "LINE FEED U+000A" -> 0x000a,
    "CARRIAGE RETURN U+000D" -> 0x000d,
    "LINE TABULATION U+000B" -> 0x000b,
    "FORM FEED U+000C" -> 0x000c,
    "NULL U+0000" -> 0x0000,
    "INFORMATION SEPARATOR ONE U+001F" -> 0x001f,
    "DELETE U+007F" -> 0x007f,
    "NEXT LINE U+0085" -> 0x0085,
    "SOFT HYPHEN U+00AD" -> 0x00ad,
    "OGHAM SPACE MARK U+1680" -> 0x1680,
    "MONGOLIAN VOWEL SEPARATOR U+180E" -> 0x180e,
    "EN QUAD U+2000" -> 0x2000,
    "HAIR SPACE U+200A" -> 0x200a,
    "ZERO WIDTH NON-JOINER U+200C" -> 0x200c,
    "ZERO WIDTH JOINER U+200D" -> 0x200d,
    "LEFT-TO-RIGHT MARK U+200E" -> 0x200e,
    "LINE SEPARATOR U+2028" -> 0x2028,
    "PARAGRAPH SEPARATOR U+2029" -> 0x2029,
    "RIGHT-TO-LEFT OVERRIDE U+202E" -> 0x202e,
    "NARROW NO-BREAK SPACE U+202F" -> 0x202f,
    "MEDIUM MATHEMATICAL SPACE U+205F" -> 0x205f,
    "WORD JOINER U+2060" -> 0x2060,
    "IDEOGRAPHIC SPACE U+3000" -> 0x3000,
    "ZERO WIDTH NO-BREAK SPACE U+FEFF" -> 0xfeff,
    "LANGUAGE TAG U+E0001" -> 0xe0001
  )

  test("DOI work IDs reject every Unicode whitespace, control, and format character (D1)") {
    ForbiddenDoiCodePoints.foreach { (name, c) =>
      val ch = cp(c)
      Vector(s"doi:10.5555/uni${ch}space", s"doi:10.5555/end$ch", s"doi:10.5555/$ch").foreach {
        id =>
          assert(!IdFormats.DoiWorkId.matches(id), s"$name accepted by DoiWorkId")
          assert(!IdFormats.isWorkId(id), s"$name accepted by isWorkId")
          val errors = Validators.work(work.copy(workId = id))
          assert(
            errors.contains(MalformedStableId("workId", id, "work ID")),
            s"$name accepted by Validators.work: $errors"
          )
      }
      // The reviewer's failure input: a DBLP ee URL with the character inside the DOI suffix.
      val ee = s"https://doi.org/10.5555/uni${ch}space"
      assert(WorkId.of(WorkNamespace.DOI, ee).isLeft, s"$name accepted by WorkId.of")
      assert(
        WorkId.authoritative(Some(ee), None, Some(DblpKey), None).isLeft,
        s"$name accepted by WorkId.authoritative"
      )
    }
  }

  test(
    "namespaced entity IDs reject every Unicode whitespace, control, and format character (Q2)"
  ) {
    ForbiddenDoiCodePoints.foreach { (name, c) =>
      val ch = cp(c)
      Vector(s"ror:uni${ch}space", s"ror:end$ch", s"ror:$ch").foreach { id =>
        assert(!IdFormats.NamespacedId.matches(id), s"$name accepted by NamespacedId")
        assert(!IdFormats.isEntityId(id), s"$name accepted by isEntityId")
        val errors = Validators.work(work.copy(venueId = Some(id)))
        assert(
          errors.contains(MalformedStableId("venueId", id, "namespaced entity ID")),
          s"$name accepted by Validators.work venueId: $errors"
        )
      }
    }
    // An unpaired surrogate is rejected too.
    assert(!IdFormats.NamespacedId.matches("ror:a\ud800b"))
    // Printable non-ASCII and ASCII punctuation stay valid.
    Vector(s"ror:caf${cp(0xe9)}", s"openalex:I${cp(0x4e2d)}1", "ror:example-institution", "x:a/b.c")
      .foreach(id => assert(IdFormats.NamespacedId.matches(id), id))
  }

  test("DOI work IDs accept printable non-ASCII suffix characters, reject unpaired surrogates") {
    Vector(
      s"doi:10.5555/caf${cp(0xe9)}",
      "doi:10.5555/a<b>;c(d)",
      s"doi:10.1000/${cp(0x65e5)}${cp(0x672c)}",
      s"doi:10.5555/math${cp(0x1d400)}"
    ).foreach(id => assert(IdFormats.isWorkId(id), id))
    val unpaired = "doi:10.5555/a" + 0xd800.toChar + "b"
    assert(!IdFormats.isWorkId(unpaired), "unpaired high surrogate accepted")
    assert(!IdFormats.isWorkId("doi:10.5555/a" + 0xdc00.toChar), "unpaired low surrogate accepted")
  }

  test("authoritative work ID prefers DOI, then arXiv, then DBLP, then OpenAlex") {
    assertEquals(
      WorkId.authoritative(Some("10.5555/scholarchain.test.0001"), None, Some(DblpKey), Some("W1")),
      Right(WorkDoi)
    )
    assertEquals(
      WorkId.authoritative(None, None, Some(DblpKey), Some("W1")),
      Right(s"dblp:$DblpKey")
    )
    assertEquals(WorkId.authoritative(None, None, None, Some("W1")), Right("openalex:W1"))
    assert(WorkId.authoritative(Some("garbage"), None, Some(DblpKey), None).isLeft)
    assert(WorkId.authoritative(None, None, None, None).isLeft)
  }

  test(
    "researcher IDs: validated ORCID (check character), OpenAlex author, or versioned identity"
  ) {
    assertEquals(ResearcherId.fromOrcid("https://orcid.org/0000-0002-1825-0097"), Right(R1))
    assertEquals(ResearcherId.fromOrcid("0000-0002-1694-233x"), Right("orcid:0000-0002-1694-233X"))
    assert(ResearcherId.fromOrcid("0000-0002-1825-0098").isLeft)
    assertEquals(
      ResearcherId.fromOpenAlex("https://openalex.org/A5023888391"),
      Right("openalex:A5023888391")
    )
    assert(ResearcherId.fromOpenAlex("W1").isLeft)
    assert(ResearcherId.scholarChainIdentity("Bad Version", "x").isLeft)
    assertEquals(ResearcherId.scholarChainIdentity("sc-id-v1", " "), Left(BlankField("anchor")))
    assertNotEquals(
      ResearcherId.scholarChainIdentity("sc-id-v2", "dblp:homepages/example/1"),
      Right(R2)
    )
    assert(IdFormats.isResearcherId(R1) && IdFormats.isResearcherId(R2))
    assert(!IdFormats.isResearcherId("orcid:0000-0002-1825-0098"))
  }
