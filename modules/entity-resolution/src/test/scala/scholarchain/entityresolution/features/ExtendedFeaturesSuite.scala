package scholarchain.entityresolution.features

import scholarchain.core.model.SourceType
import scholarchain.entityresolution.Fixtures.*

class ExtendedFeaturesSuite extends munit.FunSuite:

  private def r(
      name: String,
      affs: Seq[String] = Nil,
      coauthors: Seq[String] = Nil,
      venues: Seq[String] = Nil,
      years: Seq[Int] = Nil,
      orcid: Option[String] = None,
      id: String = "a"
  ) = ResearcherFeatureInput(id, name, orcid, None, None, affs, coauthors, venues, years)

  private def rc(
      in: ResearcherFeatureInput,
      source: SourceType = SourceType.DBLP,
      pos: Option[Int] = None,
      count: Option[Int] = None,
      s2: Option[String] = None
  ) = ResearcherContext(in, source, pos, count, s2)

  private def w(
      title: String,
      authors: Seq[String] = Nil,
      venue: Option[String] = None,
      year: Option[Int] = None,
      doi: Option[String] = None,
      id: String = "w"
  ) = WorkFeatureInput(id, title, year, venue, doi, None, None, None, authors)

  private def wc(
      in: WorkFeatureInput,
      source: SourceType = SourceType.DBLP,
      repos: Vector[String] = Vector.empty
  ) =
    WorkContext(in, source, None, repos)

  test("mf-v3 keeps every mf-v2 scalar feature value unchanged") {
    val a = r("Manish Singh 0001", coauthors = Seq("T. Wong", "S. Pont"), years = Seq(2014))
    val b = r("Singh, Manish", coauthors = Seq("T. Wong"), years = Seq(2016), id = "b")
    val v2 = MatchFeatures.researcher(a, b).toFeatureMap.filterNot(_._1.startsWith("id_"))
    val v3 = ExtendedFeatures.researcher(rc(a), rc(b))
    v2.foreach((k, v) => assertEquals(v3.get(k), Some(v), k))
    val wa = w("Deep Learning", Seq("A. B"), Some("ICDE"), Some(2020))
    val wb = w("Deep Learning.", Seq("A. B"), Some("ICDE"), Some(2021), id = "w2")
    val wv2 = MatchFeatures.work(wa, wb).toFeatureMap.filterNot(_._1.startsWith("id_"))
    val wv3 = ExtendedFeatures.work(wc(wa), wc(wb))
    wv2.foreach((k, v) => assertEquals(wv3.get(k), Some(v), k))
  }

  test("initials: equal, prefix-compatible, incompatible, absent") {
    def f(x: String, y: String) = ExtendedFeatures.researcherExtras(rc(r(x)), rc(r(y, id = "b")))
    assertEquals(f("J. K. Rowling", "Joanne K. Rowling").get("initials_equal"), Some(1.0))
    assertEquals(f("J. Rowling", "J. K. Rowling").get("initials_equal"), Some(0.0))
    assertEquals(f("J. Rowling", "J. K. Rowling").get("initials_prefix_compatible"), Some(1.0))
    assertEquals(f("J. Rowling", "M. Rowling").get("initials_prefix_compatible"), Some(0.0))
    assertEquals(f("JP Sartre", "J. P. Sartre").get("initials_equal"), Some(1.0), "names v2")
    assertEquals(f("Rowling", "J. Rowling").get("initials_equal"), None, "no given name: absent")
  }

  test("name order swapped") {
    def f(x: String, y: String) =
      ExtendedFeatures.researcherExtras(rc(r(x)), rc(r(y, id = "b"))).get("name_order_swapped")
    assertEquals(f("Wang Wei", "Wei Wang"), Some(1.0))
    assertEquals(f("WANG Wei", "Wei Wang"), Some(0.0), "v2 reads the caps family first: same order")
    assertEquals(f("Wei Wang", "Wei Wang"), Some(0.0))
    assertEquals(f("Wang", "Wei Wang"), None)
  }

  test("author position class (author order)") {
    def f(pa: Option[Int], ca: Option[Int], pb: Option[Int], cb: Option[Int]) =
      ExtendedFeatures
        .researcherExtras(
          rc(r("A B"), pos = pa, count = ca),
          rc(r("A B", id = "b"), pos = pb, count = cb)
        )
        .get("author_position_class_equal")
    assertEquals(f(Some(0), Some(3), Some(0), Some(5)), Some(1.0))
    assertEquals(f(Some(2), Some(3), Some(4), Some(5)), Some(1.0), "both last")
    assertEquals(f(Some(2), Some(3), Some(0), Some(3)), Some(0.0))
    assertEquals(f(Some(0), Some(1), Some(0), Some(3)), Some(0.0), "sole is not first")
    assertEquals(f(None, Some(3), Some(0), Some(3)), None)
    assertEquals(f(Some(5), Some(3), Some(0), Some(3)), None, "inconsistent position: absent")
  }

  test("affiliation compatibility") {
    def f(x: Seq[String], y: Seq[String]) =
      ExtendedFeatures.researcherExtras(rc(r("A B", affs = x)), rc(r("A B", affs = y, id = "b")))
    val sub = f(Seq("Dept. of Computer Science, Stanford University"), Seq("Stanford University"))
    assertEquals(sub.get("affiliation_compatible"), Some(1.0))
    assert(sub("affiliation_best_jaccard") > 0.0)
    val none = f(Seq("MIT"), Seq("ETH Zurich"))
    assertEquals(none.get("affiliation_compatible"), Some(0.0))
    assertEquals(none.get("affiliation_best_jaccard"), Some(0.0))
    val best = f(Seq("MIT", "Stanford University"), Seq("Stanford"))
    assertEquals(best.get("affiliation_best_jaccard"), Some(1.0), "best pair, not the union")
    assertEquals(f(Nil, Seq("MIT")).get("affiliation_compatible"), None)
    assertEquals(
      f(Seq("University"), Seq("MIT")).get("affiliation_compatible"),
      None,
      "only generic words"
    )
  }

  test("work author order: first author and concordance") {
    def f(a: Seq[String], b: Seq[String]) =
      ExtendedFeatures.workExtras(wc(w("T", a)), wc(w("T", b, id = "w2")))
    val same = f(Seq("Ann Lee", "Bo Chen", "Cy Diaz"), Seq("A. Lee", "B. Chen", "C. Diaz"))
    assertEquals(same.get("author_order_concordance"), Some(1.0))
    assertEquals(same.get("first_author_equal"), Some(1.0))
    val rev = f(Seq("Ann Lee", "Bo Chen", "Cy Diaz"), Seq("Cy Diaz", "Bo Chen", "Ann Lee"))
    assertEquals(rev.get("author_order_concordance"), Some(0.0))
    assertEquals(rev.get("first_author_equal"), Some(0.0))
    assertEquals(f(Seq("Ann Lee", "Bo Chen"), Seq("Ann Lee")).get("author_order_concordance"), None)
    assertEquals(f(Nil, Seq("Ann Lee")).get("first_author_equal"), None)
  }

  test("venue compatibility") {
    def f(a: Option[String], b: Option[String]) =
      ExtendedFeatures.workExtras(wc(w("T", venue = a)), wc(w("T", venue = b, id = "w2")))
    val icde = f(Some("ICDE"), Some("IEEE ICDE 2023"))
    assertEquals(icde.get("venue_token_jaccard"), Some(0.5))
    assertEquals(icde.get("venue_compatible"), Some(1.0))
    val other = f(Some("ICDE"), Some("VLDB"))
    assertEquals(
      (other.get("venue_token_jaccard"), other.get("venue_compatible")),
      (Some(0.0), Some(0.0))
    )
    assertEquals(f(None, Some("VLDB")).get("venue_compatible"), None)
    val res = ExtendedFeatures.researcherExtras(
      rc(r("A B", venues = Seq("ICDE", "SIGMOD"))),
      rc(r("A B", venues = Seq("Proc. IEEE ICDE"), id = "b"))
    )
    assertEquals(res.get("venue_compatible"), Some(1.0))
  }

  test("source reliability is the smaller prior; always present") {
    val f = ExtendedFeatures.researcher(rc(r("A B")), rc(r("A B", id = "b"), SourceType.OPENALEX))
    assertEquals(f.get("source_reliability"), Some(0.8))
    assertEquals(SourceReliability.pair(SourceType.DBLP, SourceType.ORCID), 0.9)
    assertEquals(SourceReliability.Values.keySet, SourceType.values.toSet)
  }

  test("identifier flags are recomputed with v2 normalization and every scheme") {
    val a = w("T", doi = Some("info:doi/10.1000/X"))
    val b = w("T", doi = Some("10.1000/x"), id = "w2")
    assertEquals(
      MatchFeatures.work(a, b).toFeatureMap("id_doi_invalid"),
      1.0,
      "mf-v2: v1 spelling rules"
    )
    val v3 = ExtendedFeatures.work(
      wc(a, repos = Vector("github.com/o/r")),
      wc(b, repos = Vector("https://github.com/O/R"))
    )
    assertEquals(v3("id_doi_agree"), 1.0)
    assertEquals(v3("id_doi_invalid"), 0.0)
    assertEquals(v3("id_repository_agree"), 1.0)
    assert(v3.contains("id_s2_agree"))
    val ra = rc(r("A B", orcid = Some(ValidOrcid)), s2 = Some("1"))
    val rb = rc(r("A B", orcid = Some(ValidOrcid), id = "b"), s2 = Some("2"))
    val rv3 = ExtendedFeatures.researcher(ra, rb)
    assertEquals((rv3("id_orcid_agree"), rv3("id_s2_conflict")), (1.0, 1.0))
  }

  test("mf-v3 features are symmetric, finite, and include no citation feature") {
    val ra = rc(
      r("J. K. Rowling", Seq("Univ. of Exeter"), Seq("A. B", "C. D"), Seq("ICDE"), Seq(2001)),
      pos = Some(0),
      count = Some(2)
    )
    val rb = rc(
      r("Joanne Rowling", Seq("Exeter"), Seq("A. B"), Seq("VLDB"), Seq(2005), id = "b"),
      SourceType.OPENALEX,
      Some(1),
      Some(2)
    )
    val wa = wc(
      w("Deep $\\beta$ Nets", Seq("A B", "C D", "E F"), Some("ICDE"), Some(2020), Some("10.1000/x"))
    )
    val wb = wc(
      w(
        "Deep beta nets",
        Seq("E F", "A B"),
        Some("IEEE ICDE"),
        Some(2021),
        Some("10.1000/y"),
        "w2"
      ),
      SourceType.CROSSREF
    )
    val maps = Vector(
      ExtendedFeatures.researcher(ra, rb) -> ExtendedFeatures.researcher(rb, ra),
      ExtendedFeatures.work(wa, wb) -> ExtendedFeatures.work(wb, wa)
    )
    for (x, y) <- maps do
      assertEquals(x, y)
      x.foreach((k, v) => assert(!v.isNaN && !v.isInfinite, k))
      assert(!x.keys.exists(_.contains("citation")))
  }
