package scholarchain.entityresolution.features

import scholarchain.entityresolution.Fixtures.*

class MatchFeaturesSuite extends munit.FunSuite:

  private def r(
      id: String,
      name: String,
      orcid: Option[String] = None,
      openAlex: Option[String] = None,
      dblp: Option[String] = None,
      affs: Seq[String] = Nil,
      coauthors: Seq[String] = Nil,
      venues: Seq[String] = Nil,
      years: Seq[Int] = Nil
  ) = ResearcherFeatureInput(id, name, orcid, openAlex, dblp, affs, coauthors, venues, years)

  private def w(
      id: String,
      title: String,
      year: Option[Int] = None,
      venue: Option[String] = None,
      doi: Option[String] = None,
      arxiv: Option[String] = None,
      openAlex: Option[String] = None,
      dblp: Option[String] = None,
      authors: Seq[String] = Nil
  ) = WorkFeatureInput(id, title, year, venue, doi, arxiv, openAlex, dblp, authors)

  test("similarity measures: reference values") {
    assertEqualsDouble(Similarity.jaroWinkler("martha", "marhta"), 0.9611, 0.0001)
    assertEqualsDouble(Similarity.jaroWinkler("dwayne", "duane"), 0.84, 0.0001)
    assertEqualsDouble(Similarity.jaro("dixon", "dicksonx"), 0.7667, 0.0001)
    assertEqualsDouble(Similarity.jaroWinkler("", ""), 1.0, 0.0)
    assertEqualsDouble(Similarity.jaroWinkler("a", ""), 0.0, 0.0)
    assertEqualsDouble(Similarity.jaroWinkler("abc", "xyz"), 0.0, 0.0)
    assertEquals(Similarity.jaccard(Set(1, 2), Set(2, 3)), Some(1.0 / 3.0))
    assertEquals(Similarity.jaccard(Set.empty[Int], Set(1)), None)
    assertEquals(Similarity.minAbsDifference(Seq(2001, 2010), Seq(2005, 2012)), Some(2))
    assertEquals(Similarity.minAbsDifference(Nil, Seq(1)), None)
  }

  test("researcher: name-order and DBLP-suffix variants of one name") {
    val a = r(
      "m1",
      "Manish Singh 0001",
      coauthors = Seq("Tien-Tsin Wong", "Sylvia C. Pont"),
      years = Seq(2014)
    )
    val b =
      r("m2", "Singh, Manish", coauthors = Seq("T. Wong", "Johnny Park"), years = Seq(2016, 2019))
    val f = MatchFeatures.researcher(a, b)
    assertEquals(f.nameJaroWinkler, Some(1.0))
    assertEquals(f.nameTokenJaccard, Some(1.0))
    assertEquals(f.familyNameEqual, Some(true))
    assertEquals(f.givenNamesCompatible, Some(true))
    assertEquals(f.dblpSuffixConflict, None, "only one side has a suffix: unknown, not 0")
    assert(!f.toFeatureMap.contains("dblp_suffix_conflict"))
    assertEquals(f.yearGap, Some(2))
    assertEquals(f.coauthorJaccard, Some(1.0 / 3.0))
    assertEquals(f.sharedCoauthorCount, Some(1))
    assertEquals(f.venueJaccard, None)
    assertEquals(f.affiliationJaccard, None)
    assertEquals(f.identifiers.distinct, Vector(IdAgreement.ABSENT))
  }

  test("researcher: different DBLP homonym numbers conflict") {
    val f = MatchFeatures.researcher(r("a", "Manish Singh 0001"), r("b", "Manish Singh 0002"))
    assertEquals(f.dblpSuffixConflict, Some(true))
    assertEquals(f.toFeatureMap("dblp_suffix_conflict"), 1.0)
    val same = MatchFeatures.researcher(r("a", "Manish Singh 0001"), r("b", "Manish Singh 0001"))
    assertEquals(same.toFeatureMap("dblp_suffix_conflict"), 0.0, "both known and equal: true 0")
  }

  test("researcher: incompatible given names despite the same blocking key") {
    val f = MatchFeatures.researcher(r("a", "Manish Singh"), r("b", "Mahesh Singh"))
    assertEquals(f.familyNameEqual, Some(true))
    assertEquals(f.givenNamesCompatible, Some(false))
    assert(f.nameJaroWinkler.exists(_ < 1.0))
    assertEquals(f.toFeatureMap("given_names_compatible"), 0.0)
  }

  // E1 (Session B review): a missing coauthor list was written as shared_coauthor_count 0.0.
  test("researcher: missing coauthor input is absent, a true zero overlap is 0.0") {
    val withCoauthors = r("a", "Wei Wang", coauthors = Seq("Jian Pei", "Philip S. Yu"))
    val noCoauthors = r("b", "Wei Wang") // giant-team mention, profile, or single-author work
    val disjoint = r("c", "Wei Wang", coauthors = Seq("Jiawei Han"))

    val missing = MatchFeatures.researcher(withCoauthors, noCoauthors)
    assertEquals(missing.sharedCoauthorCount, None)
    assertEquals(missing.coauthorJaccard, None)
    val mm = missing.toFeatureMap
    assert(!mm.contains("shared_coauthor_count"), s"missing input must be absent: $mm")
    assert(!mm.contains("coauthor_jaccard"))
    assertEquals(MatchFeatures.researcher(noCoauthors, withCoauthors).toFeatureMap, mm)

    val zero = MatchFeatures.researcher(withCoauthors, disjoint)
    assertEquals(zero.sharedCoauthorCount, Some(0))
    assertEquals(zero.coauthorJaccard, Some(0.0))
    val zm = zero.toFeatureMap
    assertEquals(zm.get("shared_coauthor_count"), Some(0.0))
    assertEquals(zm.get("coauthor_jaccard"), Some(0.0))

    assertNotEquals(mm.get("shared_coauthor_count"), zm.get("shared_coauthor_count"))
  }

  test("researcher: coauthor lists that only name the researcher themself are missing input") {
    // The record's own name key is removed, so a list with only the researcher is empty.
    val self = r("a", "Wei Wang", coauthors = Seq("Wei Wang", "W. Wang"))
    val other = r("b", "Wei Wang", coauthors = Seq("Jian Pei"))
    val m = MatchFeatures.researcher(self, other).toFeatureMap
    assert(!m.contains("shared_coauthor_count"))
  }

  test("researcher: missing name parts are absent, not 0") {
    val familyOnly = r("a", "Singh")
    val full = r("b", "Mahesh Singh")
    val f = MatchFeatures.researcher(familyOnly, full)
    assertEquals(f.givenNamesCompatible, None, "no given name: compatibility unknown")
    assertEquals(f.familyNameEqual, Some(true))
    val empty = MatchFeatures.researcher(r("a", "..."), full)
    assertEquals(empty.nameJaroWinkler, None)
    assertEquals(empty.nameTokenJaccard, None)
    assertEquals(empty.familyNameEqual, None)
    val m = empty.toFeatureMap
    for k <- Seq("name_jaro_winkler", "name_token_jaccard", "family_name_equal") do
      assert(!m.contains(k), s"$k must be absent: $m")
    assertEquals(empty.primarySimilarity, 0.0, "score falls back to 0.0; the map shows absence")
    val different = MatchFeatures.researcher(r("a", "Abc Xyz"), r("b", "Def Uvw"))
    assertEquals(different.toFeatureMap("name_token_jaccard"), 0.0)
    assertEquals(different.toFeatureMap("family_name_equal"), 0.0)
  }

  test("researcher identifier agreement, conflict, invalid, absent") {
    val other = "0000-0002-9834-9600"
    assert(scholarchain.core.ids.Orcid.checksumValid(other), "fixture ORCID must be valid")
    def orcidAgreement(x: Option[String], y: Option[String]) =
      MatchFeatures.researcher(r("a", "M Singh", orcid = x), r("b", "M Singh", orcid = y)).orcid
    assertEquals(
      orcidAgreement(Some(ValidOrcid), Some(s"https://orcid.org/$ValidOrcid")),
      IdAgreement.AGREE
    )
    assertEquals(orcidAgreement(Some(ValidOrcid), Some(other)), IdAgreement.CONFLICT)
    assertEquals(orcidAgreement(Some(ValidOrcid), Some(BadChecksumOrcid)), IdAgreement.INVALID)
    assertEquals(orcidAgreement(Some(ValidOrcid), None), IdAgreement.ABSENT)
    val conflict = MatchFeatures.researcher(
      r("a", "Manish Singh", orcid = Some(ValidOrcid), openAlex = Some("A1")),
      r("b", "Manish Singh", orcid = Some(other), openAlex = Some("https://openalex.org/A1"))
    )
    assert(conflict.anyIdConflict, "an identical name never hides an identifier conflict")
    assert(conflict.anyIdAgree)
    val m = conflict.toFeatureMap
    assertEquals(m("id_orcid_conflict"), 1.0)
    assertEquals(m("id_orcid_agree"), 0.0)
    assertEquals(m("id_openalex_agree"), 1.0)
    assertEquals(m("id_any_conflict"), 1.0)
    assertEquals(m("name_jaro_winkler"), 1.0)
  }

  test("researcher feature map: unknown features omitted, all values finite, symmetric") {
    val a = r("a", "Wei Wang", affs = Seq("Tsinghua University"), venues = Seq("ICDE"))
    val b = r("b", "W. Wang", affs = Seq("Tsinghua Univ., Beijing"), venues = Seq("ICDE", "VLDB"))
    val m = MatchFeatures.researcher(a, b).toFeatureMap
    assert(!m.contains("year_gap"))
    assert(!m.contains("coauthor_jaccard"))
    assertEquals(m("affiliation_jaccard"), 0.5)
    assertEquals(m("venue_jaccard"), 0.5)
    assert(m.values.forall(v => !v.isNaN && !v.isInfinite))
    assertEquals(MatchFeatures.researcher(b, a).toFeatureMap, m)
  }

  test("work: markup and case variants of one title") {
    val a = w(
      "dblp:x/A",
      "<i>Transparency</i> and Translucency.",
      year = Some(2014),
      venue = Some("Computer Vision, A Reference Guide"),
      authors = Seq("Manish Singh 0001")
    )
    val b = w(
      "openalex:W1",
      "Transparency and translucency",
      year = Some(2015),
      venue = Some("computer vision: a reference guide"),
      authors = Seq("M. Singh")
    )
    val f = MatchFeatures.work(a, b)
    assertEquals(f.titleExact, Some(true))
    assertEquals(f.titleJaroWinkler, Some(1.0))
    assertEquals(f.yearDifference, Some(1))
    assertEquals(f.sharedVenue, Some(true))
    assertEquals(f.authorJaccard, Some(1.0))
    assertEquals(f.authorCountDifference, Some(0))
    assertEqualsDouble(f.primarySimilarity, 1.0, 0.0)
  }

  test("work: DOI agreement is case-insensitive; different DOIs conflict") {
    val agree = MatchFeatures.work(
      w("a", "T", doi = Some("10.1145/ABC.1")),
      w("b", "T", doi = Some("https://doi.org/10.1145/abc.1"))
    )
    assertEquals(agree.doi, IdAgreement.AGREE)
    val conflict = MatchFeatures.work(
      w("a", "T", doi = Some("10.1145/abc.1")),
      w("b", "T", doi = Some("10.1145/abc.2"))
    )
    assertEquals(conflict.doi, IdAgreement.CONFLICT)
    assertEquals(conflict.toFeatureMap("id_any_conflict"), 1.0)
    assertEquals(
      conflict.titleExact,
      Some(true),
      "an exact title match does not remove the conflict"
    )
    val invalid = MatchFeatures.work(
      w("a", "T", doi = Some("garbage")),
      w("b", "T", doi = Some("10.1145/abc.2"))
    )
    assertEquals(invalid.doi, IdAgreement.INVALID)
  }

  test("work: an arXiv DOI is compared as arXiv, not against a publisher DOI") {
    val preprint = w("a", "T", doi = Some("10.48550/arXiv.2101.00001"))
    val published = w("b", "T", doi = Some("10.1145/abc.1"), arxiv = Some("arXiv:2101.00001v2"))
    val f = MatchFeatures.work(preprint, published)
    assertEquals(f.doi, IdAgreement.ABSENT)
    assertEquals(f.arxiv, IdAgreement.AGREE)
    assert(!f.anyIdConflict)
  }

  test("work feature map: omitted unknowns, finite, symmetric") {
    val a = w("a", "Graph Mining", dblp = Some("conf/x/A1"))
    val b = w("b", "Graph Mining at Scale", dblp = Some("conf/x/A2"), year = Some(2020))
    val f = MatchFeatures.work(a, b)
    assertEquals(f.dblp, IdAgreement.CONFLICT)
    val m = f.toFeatureMap
    assert(!m.contains("year_difference"))
    assert(!m.contains("shared_venue"))
    assert(!m.contains("author_jaccard"))
    assert(m.values.forall(v => !v.isNaN && !v.isInfinite))
    assertEquals(MatchFeatures.work(b, a).toFeatureMap, m)
  }

  test("work: a missing title is absent; two known, different titles give true zeros") {
    val untitled = MatchFeatures.work(w("a", "..."), w("b", "Graph Mining"))
    assertEquals(untitled.titleJaroWinkler, None)
    assertEquals(untitled.titleTokenJaccard, None)
    assertEquals(untitled.titleExact, None)
    val um = untitled.toFeatureMap
    for k <- Seq("title_jaro_winkler", "title_token_jaccard", "title_exact") do
      assert(!um.contains(k), s"$k must be absent: $um")
    assertEquals(untitled.primarySimilarity, 0.0)
    val different = MatchFeatures.work(w("a", "Abc"), w("b", "Xyz"))
    val dm = different.toFeatureMap
    assertEquals(dm.get("title_token_jaccard"), Some(0.0))
    assertEquals(dm.get("title_exact"), Some(0.0))
    assertEquals(dm.get("title_jaro_winkler"), Some(0.0))
  }
