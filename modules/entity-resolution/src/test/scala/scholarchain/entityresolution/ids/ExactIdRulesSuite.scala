package scholarchain.entityresolution.ids

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.MatchEntityKind
import scholarchain.entityresolution.Fixtures.*
import scholarchain.entityresolution.features.{IdAgreement, MatchFeatures, WorkFeatureInput}

class ExactIdRulesSuite extends munit.FunSuite:

  import IdentifierNormalization as N

  test("DOI: every documented spelling gives the core DOI work ID") {
    val spellings = Vector(
      "10.1000/ABC",
      "doi:10.1000/abc",
      "DOI: 10.1000/abc",
      "doi : 10.1000/abc",
      "DOI 10.1000/abc",
      "info:doi/10.1000/abc",
      "urn:doi:10.1000/abc",
      "https://doi.org/10.1000/abc",
      "http://dx.doi.org/10.1000/abc",
      "doi.org/10.1000/abc",
      "https://www.doi.org/10.1000%2Fabc",
      " 10.1000/abc​ "
    )
    for s <- spellings do assertEquals(N.doi(s), Right("doi:10.1000/abc"), s)
    assert(Identifiers.doi("info:doi/10.1000/abc").isLeft, "v1 frozen: does not know info:doi/")
  }

  test("DOI: malformed values are Left, never dropped") {
    for s <- Vector("10.1000", "https://doi.org/10.1000%2", "not a doi", "doi.org/10.1000/%FF", "")
    do assert(N.doi(s).isLeft, s)
  }

  test("ORCID, arXiv, OpenAlex reuse the core parsers") {
    assertEquals(N.orcid("0000 0002 1694 233x"), Right(s"orcid:$ValidOrcid"))
    assertEquals(N.orcid(s"https://orcid.org/$ValidOrcid"), Right(s"orcid:$ValidOrcid"))
    assert(N.orcid(BadChecksumOrcid).isLeft)
    assertEquals(N.arxiv("arXiv:2101.00001v2"), Right("arxiv:2101.00001"))
    assertEquals(N.arxiv("https://arxiv.org/abs/2101.00001"), Right("arxiv:2101.00001"))
    assertEquals(N.openAlexWork("https://openalex.org/W123"), Right("openalex:W123"))
    assertEquals(N.openAlexAuthor("a55"), Right("openalex:A55"))
    assert(N.openAlexAuthor("W55").isLeft)
  }

  test("Semantic Scholar paper and author IDs") {
    val hex = "0123456789ABCDEF0123456789abcdef01234567"
    val want = Right("s2-paper:" + hex.toLowerCase(java.util.Locale.ROOT))
    assertEquals(N.semanticScholarPaper(hex), want)
    assertEquals(
      N.semanticScholarPaper(s"https://www.semanticscholar.org/paper/Some-Title/$hex"),
      want
    )
    assertEquals(
      N.semanticScholarPaper(s"https://api.semanticscholar.org/graph/v1/paper/$hex"),
      want
    )
    assert(N.semanticScholarPaper(hex.drop(1)).isLeft)
    assertEquals(
      N.semanticScholarAuthor("https://www.semanticscholar.org/author/John-Doe/0001234"),
      Right("s2-author:1234")
    )
    assertEquals(N.semanticScholarAuthor("s2-author:42"), Right("s2-author:42"))
    assert(N.semanticScholarAuthor("0").isLeft)
    assert(N.semanticScholarAuthor("abc").isLeft)
  }

  test("repository URLs normalize to one ID per repository") {
    val want = Right("repo:github.com/owner/repo")
    for s <- Vector(
        "https://GitHub.com/Owner/Repo.git",
        "git@github.com:Owner/Repo.git",
        "github.com/owner/repo/tree/main/src",
        "http://www.github.com/owner/repo/",
        "git+https://github.com/owner/repo#readme",
        "https://github.com/owner/repo?tab=readme"
      )
    do assertEquals(N.repositoryUrl(s), want, s)
    assertEquals(
      N.repositoryUrl("https://gitlab.com/Group/Sub/Proj/-/tree/main"),
      Right("repo:gitlab.com/group/sub/proj")
    )
    assertEquals(
      N.repositoryUrl("https://example.org/Data/Set"),
      Right("repo:example.org/Data/Set")
    )
  }

  test("repository URLs: user information, ports, missing paths, and bad hosts are refused") {
    for s <- Vector(
        "https://user@github.com/o/r",
        "https://github.com:8443/o/r",
        "https://github.com/onlyowner",
        "https://localhost/x",
        "ftp://example.org/x",
        "",
        "https://exa mple.org/x"
      )
    do assert(N.repositoryUrl(s).isLeft, s)
  }

  test("every accepted value is a well-formed namespaced or stable ID") {
    val ids = Vector(
      N.doi("10.1000/x"),
      N.orcid(ValidOrcid),
      N.semanticScholarPaper("a" * 40),
      N.semanticScholarAuthor("7"),
      N.repositoryUrl("https://github.com/o/r"),
      N.dblpPersonKey("Manish Singh 0001")
    ).map(_.toOption.get)
    ids.foreach(id => assert(IdFormats.isEntityId(id) || id.startsWith("dblp-person:"), id))
  }

  private def work(pairs: (IdScheme, Option[String])*) = IdentifierSet.of(pairs*)

  private def agreementOf(kind: MatchEntityKind, a: IdentifierSet, b: IdentifierSet) =
    ExactIdRules.compare(kind, a, b).toMap

  test("work comparison: agree, conflict, absent, invalid; symmetric") {
    val W = MatchEntityKind.WORK
    val a = work(
      IdScheme.DOI -> Some("https://doi.org/10.1000/ABC"),
      IdScheme.OPENALEX_WORK -> Some("W1")
    )
    val b = work(IdScheme.DOI -> Some("doi:10.1000/abc"), IdScheme.OPENALEX_WORK -> Some("W2"))
    val c = work(IdScheme.DOI -> Some("10.1000/other"))
    val bad = work(IdScheme.DOI -> Some("10.1000"))
    assertEquals(agreementOf(W, a, b)(IdScheme.DOI), IdAgreement.AGREE)
    assertEquals(agreementOf(W, a, b)(IdScheme.OPENALEX_WORK), IdAgreement.CONFLICT)
    assertEquals(agreementOf(W, a, c)(IdScheme.DOI), IdAgreement.CONFLICT)
    assertEquals(agreementOf(W, a, c)(IdScheme.OPENALEX_WORK), IdAgreement.ABSENT)
    assertEquals(agreementOf(W, a, bad)(IdScheme.DOI), IdAgreement.INVALID)
    for (x, y) <- Vector(a -> b, a -> c, b -> bad, a -> IdentifierSet.empty) do
      assertEquals(ExactIdRules.compare(W, x, y), ExactIdRules.compare(W, y, x))
  }

  test("an arXiv-assigned DOI is compared as its arXiv ID, never as a conflicting DOI") {
    val W = MatchEntityKind.WORK
    val preprint = work(IdScheme.DOI -> Some("10.48550/arXiv.2101.00001"))
    val published =
      work(IdScheme.DOI -> Some("10.1109/X.2021.1"), IdScheme.ARXIV -> Some("arXiv:2101.00001v3"))
    val r = agreementOf(W, preprint, published)
    assertEquals(r(IdScheme.ARXIV), IdAgreement.AGREE)
    assertEquals(r(IdScheme.DOI), IdAgreement.ABSENT)
  }

  test("multi-valued schemes agree on any shared value, conflict when disjoint") {
    val W = MatchEntityKind.WORK
    val a =
      IdentifierSet(Map(IdScheme.REPOSITORY_URL -> Vector("github.com/o/a", "github.com/o/b")))
    val b = IdentifierSet(Map(IdScheme.REPOSITORY_URL -> Vector("https://github.com/O/B.git")))
    val c = IdentifierSet(Map(IdScheme.REPOSITORY_URL -> Vector("github.com/o/c")))
    assertEquals(agreementOf(W, a, b)(IdScheme.REPOSITORY_URL), IdAgreement.AGREE)
    assertEquals(agreementOf(W, a, c)(IdScheme.REPOSITORY_URL), IdAgreement.CONFLICT)
  }

  test("flags: every scheme, summary flags, and counts; ABSENT is all zero") {
    val W = MatchEntityKind.WORK
    val a = work(IdScheme.DOI -> Some("10.1000/x"), IdScheme.S2_PAPER -> Some("a" * 40))
    val b = work(IdScheme.DOI -> Some("10.1000/x"), IdScheme.S2_PAPER -> Some("b" * 40))
    val f = ExactIdRules.flags(W, a, b)
    for s <- IdScheme.forKind(W) do
      assert(
        f.contains(s.agreeFeature) && f.contains(s.conflictFeature) && f.contains(s.invalidFeature)
      )
    assertEquals(f("id_doi_agree"), 1.0)
    assertEquals(f("id_s2_conflict"), 1.0)
    assertEquals(
      f("id_repository_agree") + f("id_repository_conflict") + f("id_repository_invalid"),
      0.0
    )
    assertEquals((f("external_id_agree_count"), f("external_id_conflict_count")), (1.0, 1.0))
    assertEquals((f("id_any_agree"), f("id_any_conflict")), (1.0, 1.0))
  }

  test("researcher schemes: ORCID authoritative, OpenAlex, Semantic Scholar, DBLP aggregator") {
    val R = MatchEntityKind.RESEARCHER
    assertEquals(
      IdScheme.forKind(R).map(s => s -> s.authority).toMap,
      Map(
        IdScheme.ORCID -> IdAuthority.AUTHORITATIVE,
        IdScheme.OPENALEX_AUTHOR -> IdAuthority.AGGREGATOR,
        IdScheme.S2_AUTHOR -> IdAuthority.AGGREGATOR,
        IdScheme.DBLP_PERSON -> IdAuthority.AGGREGATOR
      )
    )
    val a = IdentifierSet.of(IdScheme.ORCID -> Some(ValidOrcid), IdScheme.S2_AUTHOR -> Some("1"))
    val b = IdentifierSet.of(
      IdScheme.ORCID -> Some(s"https://orcid.org/$ValidOrcid"),
      IdScheme.S2_AUTHOR -> Some("2")
    )
    val v = ExactIdRules.verdict(R, ExactIdRules.flags(R, a, b))
    assertEquals(v.exactAgreement, Vector(IdScheme.ORCID))
    assertEquals(v.aggregatorConflicts, Vector(IdScheme.S2_AUTHOR))
    assert(v.blocksMerge)
  }

  test("verdict reads mf-v2 candidate flags and sorts conflicts by authority") {
    def w(doi: String, dblp: String) =
      WorkFeatureInput("x", "T", None, None, Some(doi), None, None, Some(dblp), Nil)
    val f = MatchFeatures.work(w("10.1000/a", "conf/a/1"), w("10.1000/b", "conf/a/2")).toFeatureMap
    val v = ExactIdRules.verdict(MatchEntityKind.WORK, f)
    assertEquals(v.authoritativeConflicts, Vector(IdScheme.DOI))
    assertEquals(v.aggregatorConflicts, Vector(IdScheme.DBLP_RECORD))
    val repo = ExactIdRules.verdict(
      MatchEntityKind.WORK,
      Map("id_repository_conflict" -> 1.0, "id_repository_agree" -> 0.0)
    )
    assertEquals(repo.corroboratingConflicts, Vector(IdScheme.REPOSITORY_URL))
    assert(!repo.blocksMerge, "a repository URL disagreement never blocks a merge")
    val repoAgree = ExactIdRules.verdict(MatchEntityKind.WORK, Map("id_repository_agree" -> 1.0))
    assertEquals(repoAgree.exactAgreement, Vector.empty, "a repository URL agreement is not exact")
  }
