package scholarchain.entityresolution.blocking

import scholarchain.entityresolution.Fixtures.*

class BlockingKeysSuite extends munit.FunSuite:
  import BlockingKeyType.*

  private val p = policy()

  private def researcher(
      name: String,
      coauthors: Seq[String] = Nil,
      aff: Option[String] = None,
      orcid: Option[String] = None,
      openAlex: Option[String] = None
  ) = BlockingKeys.researcher(ResearcherBlockingInput(name, coauthors, aff, orcid, openAlex), p)

  test("researcher primary key: family name plus first initial, with the policy version") {
    val ks = researcher("Manish Singh 0001")
    assertEquals(ks.primary.map(_.render), Some("er-v1/RN/singh|m"))
    assertEquals(researcher("Singh, M.").primary, ks.primary)
    assertEquals(researcher("MANISH SINGH").primary, ks.primary)
  }

  test("the policy version is part of every key") {
    val v2 = policy(version = "er-v2")
    val ks = BlockingKeys.researcher(
      ResearcherBlockingInput("Manish Singh", Nil, None, Some(ValidOrcid), None),
      v2
    )
    assertEquals(ks.primary.map(_.render), Some("er-v2/RN/singh|m"))
    assertEquals(ks.exactIdKeys.map(_.render), Vector(s"er-v2/RO/orcid:$ValidOrcid"))
  }

  test("researcher coauthor segments: own name removed, sorted, distinct, bounded") {
    val ks = researcher(
      "Manish Singh 0001",
      coauthors = Seq("Tien-Tsin Wong", "Manish Singh 0001", "Sylvia C. Pont", "T. Wong")
    )
    assertEquals(ks.refinements(RESEARCHER_COAUTHOR), Vector("RC=pont_s", "RC=wong_t"))
    val many = (1 to 20).map(i => s"Author Name$i")
    val bounded = BlockingKeys.researcher(
      ResearcherBlockingInput("Manish Singh", many, None, None, None),
      policy(maxCoauthorSegments = 3)
    )
    assertEquals(
      bounded.refinements(RESEARCHER_COAUTHOR),
      Vector("RC=name10_a", "RC=name11_a", "RC=name12_a")
    )
  }

  test("researcher affiliation segment skips generic words") {
    val ks = researcher(
      "Manish Singh",
      aff = Some("Dept. of Computer Science, University of Toronto, Canada")
    )
    assertEquals(ks.refinements(RESEARCHER_AFFILIATION), Vector("RA=toronto_canada"))
    assertEquals(
      researcher("Manish Singh", aff = Some("University of")).refinements(RESEARCHER_AFFILIATION),
      Vector.empty
    )
  }

  test("researcher exact-ID keys and malformed identifiers") {
    val ok = researcher(
      "Manish Singh",
      orcid = Some(s"https://orcid.org/$ValidOrcid"),
      openAlex = Some("A5023888391")
    )
    assertEquals(
      ok.exactIdKeys.map(_.render),
      Vector("er-v1/RO/orcid:0000-0002-1694-233X", "er-v1/RX/openalex:A5023888391")
    )
    assertEquals(ok.identifierErrors, Vector.empty)
    val bad = researcher("Manish Singh", orcid = Some(BadChecksumOrcid))
    assertEquals(bad.exactIdKeys, Vector.empty)
    assertEquals(
      bad.identifierErrors.size,
      1,
      "a malformed ORCID is reported, never silently dropped"
    )
  }

  test("a researcher name with no family name has no primary key") {
    assertEquals(researcher("...").primary, None)
  }

  private def work(
      title: String,
      year: Option[Int] = Some(2014),
      venue: Option[String] = None,
      doi: Option[String] = None,
      arxiv: Option[String] = None,
      openAlex: Option[String] = None
  ) = BlockingKeys.work(WorkBlockingInput(title, year, venue, doi, arxiv, openAlex), p)

  test("work primary key: title prefix plus year") {
    val ks = work("Transparency and Translucency.")
    assertEquals(ks.primary.map(_.render), Some("er-v1/WT/transparency_translucency|2014"))
    assertEquals(work("<i>TRANSPARENCY</i> and translucency").primary, ks.primary)
    assertEquals(
      work("Transparency and Translucency.", year = None).primary.map(_.value),
      Some("transparency_translucency|-")
    )
    val long = work("The Art of Computer Programming Volume One", year = Some(1968))
    assertEquals(long.primary.map(_.value), Some("art_computer_programming_volume|1968"))
  }

  test("work refinement segments: full-title hash and venue") {
    val a =
      work("Transparency and Translucency.", venue = Some("Computer Vision, A Reference Guide"))
    val b =
      work("transparency AND translucency", venue = Some("Computer Vision: A Reference Guide"))
    assertEquals(a.refinements(WORK_FULL_TITLE), b.refinements(WORK_FULL_TITLE))
    assert(a.refinements(WORK_FULL_TITLE).head.matches("WF=[0-9a-f]{16}"))
    assertEquals(a.refinements(WORK_VENUE), Vector("WV=computer_vision_reference"))
    assertEquals(a.refinements(WORK_VENUE), b.refinements(WORK_VENUE))
    assertNotEquals(
      work("Transparency and Translucency in Glass").refinements(WORK_FULL_TITLE),
      a.refinements(WORK_FULL_TITLE)
    )
  }

  test("work exact-ID keys, including arXiv from an arXiv DOI") {
    val ks = work(
      "Some Title",
      doi = Some("https://doi.org/10.48550/arXiv.2101.00001"),
      openAlex = Some("https://openalex.org/W2741809807")
    )
    assertEquals(
      ks.exactIdKeys.map(_.render),
      Vector(
        "er-v1/WA/arxiv:2101.00001",
        "er-v1/WD/doi:10.48550/arxiv.2101.00001",
        "er-v1/WO/openalex:W2741809807"
      )
    )
    val dup =
      work("Some Title", doi = Some("10.48550/arXiv.2101.00001"), arxiv = Some("2101.00001v2"))
    assertEquals(dup.exactIdKeys.count(_.keyType == WORK_ARXIV), 1, "duplicate exact keys collapse")
    assertEquals(work("T", doi = Some("garbage")).identifierErrors.size, 1)
  }

  test("a blank title has no primary key") {
    assertEquals(work("  ...  ").primary, None)
  }

  test("rendered keys parse back, including exact-ID values with slashes") {
    val keys = work(
      "Transparency and Translucency.",
      doi = Some("10.1007/978-0-387-31439-6_559")
    ).exactIdKeys ++
      researcher("Manish Singh").primary.toVector
    keys.foreach(k => assertEquals(BlockingKey.parse(k.render), Right(k)))
    assert(BlockingKey.parse("bad").isLeft)
    assert(BlockingKey.parse("er-v1/ZZ/x").isLeft)
    assert(BlockingKey.parse("ER V1/RN/x").isLeft)
    assert(BlockingKey.parse("er-v1/RN/has space").isLeft)
  }
