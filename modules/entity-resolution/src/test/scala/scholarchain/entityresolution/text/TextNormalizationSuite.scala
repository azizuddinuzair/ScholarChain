package scholarchain.entityresolution.text

import scholarchain.entityresolution.Fixtures.*

class TextNormalizationSuite extends munit.FunSuite:
  import TextNormalization.*

  test("diacritics fold through NFKD and mark removal") {
    assertEquals(normalize("Ångström Dvořák Ünal Çelik"), "angstrom dvorak unal celik")
    assertEquals(normalize("école"), "ecole") // decomposed input
    assertEquals(normalize("école"), "ecole") // precomposed input
  }

  test("letters NFKD does not decompose are folded explicitly") {
    assertEquals(
      normalize("Straße Øystein Łukasz Æsir Œuvre Þór Đorđe"),
      "strasse oystein lukasz aesir oeuvre thor dorde"
    )
  }

  test("compatibility forms: ligatures and full-width letters") {
    assertEquals(normalize("ﬁnite ＡＢＣ"), "finite abc")
  }

  test("hyphens and apostrophes join, other punctuation separates") {
    assertEquals(normalize("O'Brien"), "obrien")
    assertEquals(normalize("O’Brien"), "obrien")
    assertEquals(normalize("Tien-Tsin"), "tientsin")
    assertEquals(normalize("J.K."), "j k")
    assertEquals(normalize("  a,,b..c;  d  "), "a b c d")
    assertEquals(normalize("A–B"), "a b") // an en dash is a separator, not a joiner
  }

  test("Turkish letters fold to ASCII under the root locale") {
    assertEquals(normalize("İSTANBUL Iğdır ışık"), "istanbul igdir isik")
  }

  test("normalization is invariant under Turkish and other locale case rules (Phase 3 M2)") {
    val input = "IŞIK İnci INTEGRATION Iñigo"
    // A Turkish-locale lowercase really differs: it yields dotless ı.
    assertNotEquals("INTEGRATION".toLowerCase(Turkish), "integration")
    val outputs = localeVariants(input).map(normalize).distinct
    assertEquals(outputs, Vector("isik inci integration inigo"))
  }

  test("dotless i and dotted capital I fold to ASCII i") {
    assertEquals(foldDiacritics("ı"), "i")
    assertEquals(foldDiacritics("İ"), "i")
    assertEquals(foldDiacritics("I"), "i")
  }

  test("non-Latin letters are kept") {
    assertEquals(normalize("王 伟"), "王 伟")
    assertEquals(normalize("Ελένη"), "ελενη")
  }

  test("tokens and empty input") {
    assertEquals(tokens("Avinash C. Kak"), Vector("avinash", "c", "kak"))
    assertEquals(tokens("..."), Vector.empty)
    assertEquals(normalize(""), "")
  }
