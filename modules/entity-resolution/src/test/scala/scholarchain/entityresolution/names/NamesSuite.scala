package scholarchain.entityresolution.names

import scholarchain.entityresolution.Fixtures.*

class NamesSuite extends munit.FunSuite:
  import Names.*

  test("DBLP homonym suffix is removed and kept") {
    assertEquals(stripDblpSuffix("Manish Singh 0001"), ("Manish Singh", Some("0001")))
    assertEquals(stripDblpSuffix("Gaurav Srivastava 0004 "), ("Gaurav Srivastava", Some("0004")))
    assertEquals(stripDblpSuffix("Manish Singh"), ("Manish Singh", None))
    // Not a DBLP suffix: not exactly four digits, or no preceding name.
    assertEquals(stripDblpSuffix("Agent 007"), ("Agent 007", None))
    assertEquals(stripDblpSuffix("Wei Wang 00012"), ("Wei Wang 00012", None))
    val p = parse("Manish Singh 0001")
    assertEquals(p.dblpSuffix, Some("0001"))
    assertEquals(p.normalized, "manish singh")
    assertEquals(nameKey("Manish Singh 0001"), Some("singh|m"))
  }

  test("name order: 'Family, Given' and 'Given Family' agree") {
    assertEquals(parse("Singh, Manish"), parse("Manish Singh"))
    assertEquals(nameKey("Singh, M."), Some("singh|m"))
    assertEquals(normalizedName("Aggarwal, J. K."), "j k aggarwal")
    assertEquals(parse("Aggarwal, J. K.").familyTokens, Vector("aggarwal"))
  }

  test("initials with and without spaces and periods") {
    val a = parse("J. K. Aggarwal")
    val b = parse("J.K. Aggarwal")
    assertEquals(a, b)
    assertEquals(a.givenTokens, Vector("j", "k"))
    assertEquals(a.initials, Vector("j", "k"))
    assertEquals(parse("Avinash C. Kak").initials, Vector("a", "c"))
  }

  test("particles join the family name and are dropped from the family key") {
    val p = parse("Ludwig van Beethoven")
    assertEquals(p.givenTokens, Vector("ludwig"))
    assertEquals(p.familyTokens, Vector("van", "beethoven"))
    assertEquals(p.familyKey, "beethoven")
    assertEquals(nameKey("van Beethoven, Ludwig"), nameKey("Ludwig van Beethoven"))
    assertEquals(nameKey("Jan van der Berg"), Some("berg|j"))
  }

  test("particle-like surnames and given names are not swallowed") {
    // `Le` as a family name.
    assertEquals(nameKey("Quoc V. Le"), Some("le|q"))
    // `Le` as a given name: at least one given token always stays.
    assertEquals(nameKey("Le Song"), Some("song|l"))
    assertEquals(nameKey("Da Silva"), Some("silva|d"))
  }

  test("hyphenated names join") {
    assertEquals(nameKey("Hector Garcia-Molina"), Some("garciamolina|h"))
    assertEquals(nameKey("Tien-Tsin Wong"), Some("wong|t"))
    assertEquals(parse("Tien-Tsin Wong").givenTokens, Vector("tientsin"))
  }

  test("generational suffixes are removed in both orders") {
    assertEquals(nameKey("Martin Luther King Jr."), Some("king|m"))
    assertEquals(nameKey("King, Martin Luther, Jr."), Some("king|m"))
    assertEquals(parse("King, Martin Luther, Jr."), parse("Martin Luther King Jr."))
  }

  test("Unicode and diacritics in names") {
    assertEquals(nameKey("José Müller"), Some("muller|j"))
    assertEquals(nameKey("Jose Muller"), Some("muller|j"))
    assertEquals(nameKey("Łukasz Dąbrowski"), Some("dabrowski|l"))
    assertEquals(nameKey("Ünal, Çağrı"), Some("unal|c"))
    assertEquals(nameKey("王 伟"), Some("伟|王"))
  }

  test("Turkish names give one key under every locale's case rules") {
    val names = Vector("Işıl İnan", "IŞIL INAN", "İnan, Işıl")
    val keys = names.flatMap(localeVariants).map(nameKey).distinct
    assertEquals(keys, Vector(Some("inan|i")))
  }

  test("a name with no family name gives no key") {
    assertEquals(nameKey("..."), None)
    assertEquals(nameKey(""), None)
    assertEquals(nameKey("Madonna"), Some("madonna|-"))
  }

  test("given-name compatibility") {
    assert(givenNamesCompatible(parse("M. Singh"), parse("Manish Singh")))
    assert(givenNamesCompatible(parse("Manish K. Singh"), parse("Manish Singh")))
    assert(!givenNamesCompatible(parse("Manish Singh"), parse("Mahesh Singh")))
    assert(givenNamesCompatible(parse("Singh"), parse("Mahesh Singh")))
    assert(!givenNamesCompatible(parse("J. K. Aggarwal"), parse("J. R. Aggarwal")))
  }
