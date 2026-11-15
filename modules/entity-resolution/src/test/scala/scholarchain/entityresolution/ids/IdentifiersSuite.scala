package scholarchain.entityresolution.ids

import scholarchain.core.ids.WorkId
import scholarchain.core.model.WorkNamespace
import scholarchain.entityresolution.Fixtures.*

class IdentifiersSuite extends munit.FunSuite:
  import Identifiers.*

  test("DOI: resolver prefixes, labels, and case") {
    val expected = Right("doi:10.1007/978-0-387-31439-6_559")
    assertEquals(doi("https://doi.org/10.1007/978-0-387-31439-6_559"), expected)
    assertEquals(doi("http://dx.doi.org/10.1007/978-0-387-31439-6_559"), expected)
    assertEquals(doi("doi:10.1007/978-0-387-31439-6_559"), expected)
    assertEquals(doi("DOI: 10.1007/978-0-387-31439-6_559"), expected)
    assertEquals(doi("  10.1007/978-0-387-31439-6_559 "), expected)
    assertEquals(doi("10.1109/ICCV.2019.00001"), Right("doi:10.1109/iccv.2019.00001"))
  }

  test("DOI normalization reuses the core work-ID function") {
    val raw = "https://doi.org/10.1145/ABC.123"
    assertEquals(doi(raw), WorkId.of(WorkNamespace.DOI, raw))
  }

  test("DOI: malformed input is a Left") {
    assert(doi("not a doi").isLeft)
    assert(doi("10.12/too-short-registrant").isLeft)
  }

  test("DOI capital I lowercases to ASCII i, never Turkish dotless i (Phase 3 M2 input)") {
    // The default-locale case is covered by core's StableIdsSuite (core performs the lowercasing);
    // this module never changes the JVM default locale (see Fixtures.localeVariants).
    val got = doi("10.1109/IGARSS52108.2023.10281729")
    assertEquals(got, Right("doi:10.1109/igarss52108.2023.10281729"))
    assert(got.toOption.get.forall(_ < 128), "ASCII only")
  }

  test("arXiv: labels, URLs, versions, old-style IDs") {
    assertEquals(arxiv("2101.00001"), Right("arxiv:2101.00001"))
    assertEquals(arxiv("arXiv:2101.00001v3"), Right("arxiv:2101.00001"))
    assertEquals(arxiv("https://arxiv.org/abs/2101.00001v3"), Right("arxiv:2101.00001"))
    assertEquals(arxiv("http://export.arxiv.org/pdf/2101.00001v2.pdf"), Right("arxiv:2101.00001"))
    assertEquals(arxiv("ARXIV:cs/0101001v1"), Right("arxiv:cs/0101001"))
    assert(arxiv("arxiv.org/abs/not-an-id").isLeft)
  }

  test("arXiv-assigned DOI maps to the arXiv ID") {
    val d = doi("10.48550/arXiv.2101.00001").toOption.get
    assertEquals(arxivFromDoi(d), Some("arxiv:2101.00001"))
    assertEquals(arxivFromDoi("doi:10.1007/978-0-387-31439-6_559"), None)
  }

  test("ORCID: forms accepted and checksum enforced") {
    val expected = Right(s"orcid:$ValidOrcid")
    assertEquals(orcid(ValidOrcid), expected)
    assertEquals(orcid("0000-0002-1694-233x"), expected)
    assertEquals(orcid(s"https://orcid.org/$ValidOrcid"), expected)
    assertEquals(orcid(s"orcid.org/$ValidOrcid"), expected)
    assertEquals(orcid(s"orcid:$ValidOrcid"), expected)
    assert(orcid(BadChecksumOrcid).isLeft, "wrong check character")
    assert(orcid("0000-0002-1694").isLeft)
  }

  test("OpenAlex work and author IDs") {
    assertEquals(openAlexWork("https://openalex.org/W2741809807"), Right("openalex:W2741809807"))
    assertEquals(
      openAlexWork("https://api.openalex.org/works/W2741809807"),
      Right("openalex:W2741809807")
    )
    assertEquals(openAlexWork("openalex:w123"), Right("openalex:W123"))
    assertEquals(openAlexAuthor("A5023888391"), Right("openalex:A5023888391"))
    assertEquals(openAlexAuthor("https://openalex.org/a5023888391"), Right("openalex:A5023888391"))
    assert(openAlexAuthor("W2741809807").isLeft, "work ID is not an author ID")
    assert(openAlexWork("A5023888391").isLeft, "author ID is not a work ID")
  }

  test("DBLP work key") {
    assertEquals(dblpWork("reference/vision/Singh14"), Right("dblp:reference/vision/Singh14"))
    assert(dblpWork("no-slash").isLeft)
  }
