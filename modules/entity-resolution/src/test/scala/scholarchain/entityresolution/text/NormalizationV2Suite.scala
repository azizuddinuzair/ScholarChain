package scholarchain.entityresolution.text

import scholarchain.entityresolution.names.{Names, NamesV2}
import scholarchain.entityresolution.titles.{Titles, TitlesV2}

/** Normalization version 2 (Unicode format characters, apostrophes, name order, initials, TeX
  * markup), next to version 1, which stays unchanged for `modules/hadoop`.
  */
class NormalizationV2Suite extends munit.FunSuite:

  test("text v2 removes format characters without a space; v1 is unchanged") {
    for fmt <- Vector("­", "​", "‌", "‍", "⁠", "﻿") do
      assertEquals(TextNormalizationV2.normalize(s"Gar${fmt}cia"), "garcia", fmt)
    assertEquals(TextNormalization.normalize("Gar­cia"), "gar cia", "v1 frozen")
  }

  test("text v2 joins more apostrophe-like characters") {
    for q <- Vector("‘", "′", "ʻ", "'", "’") do
      assertEquals(TextNormalizationV2.normalize(s"O${q}Brien"), "obrien", q)
    assertEquals(TextNormalization.normalize("O‘Brien"), "o brien", "v1 frozen")
  }

  test("text v2: Unicode whitespace and punctuation collapse; empty input gives no tokens") {
    assertEquals(TextNormalizationV2.normalize("  Deep Learning,　NOW!  "), "deep learning now")
    assertEquals(TextNormalizationV2.tokens("  ...  "), Vector.empty)
    assertEquals(TextNormalizationV2.normalize("Straße İstanbul"), "strasse istanbul")
  }

  test("names v2: an upper-case family name written first") {
    val p = NamesV2.parse("WANG Wei")
    assertEquals(p.familyKey, "wang")
    assertEquals(p.givenTokens, Vector("wei"))
    assertEquals(Names.parse("WANG Wei").familyKey, "wei", "v1 frozen")
    val s = NamesV2.parse("SARTRE Jean-Paul")
    assertEquals((s.familyKey, s.givenTokens), ("sartre", Vector("jeanpaul")))
  }

  test("names v2: no family-first reading for all-caps names or short caps tokens") {
    assertEquals(NamesV2.parse("WANG WEI").familyKey, "wei")
    assertEquals(NamesV2.parse("LI Wei"), Names.parse("LI Wei"), "documented limit")
  }

  test("names v2: concatenated initials without vowels are split") {
    val p = NamesV2.parse("JP Sartre")
    assertEquals(p.givenTokens, Vector("j", "p"))
    assertEquals(p.familyKey, "sartre")
    assertEquals(Names.parse("JP Sartre").givenTokens, Vector("jp"), "v1 frozen")
    assertEquals(NamesV2.parse("Sartre, JRR").givenTokens, Vector("j", "r", "r"))
    assertEquals(NamesV2.parse("AJ Smith").givenTokens, Vector("aj"), "a vowel: kept as a word")
    assertEquals(NamesV2.nameKey("JP Sartre"), Some("sartre|j"))
  }

  test("names v2: format characters, apostrophes, and the DBLP homonym number") {
    assertEquals(NamesV2.parse("Mar­tin Schmidt").givenTokens, Vector("martin"))
    assertEquals(NamesV2.parse("O‘Brien, Pat").familyKey, "obrien")
    val p = NamesV2.parse("Manish Singh 0001")
    assertEquals(p, Names.parse("Manish Singh 0001"))
    assertEquals(p.dblpSuffix, Some("0001"))
    assertEquals(NamesV2.parse("WANG Wei 0002").dblpSuffix, Some("0002"))
  }

  test("names v2 agrees with v1 on ordinary names") {
    for n <- Vector("Manish Singh", "Singh, Manish", "Ludwig van Beethoven", "J. K. Rowling", "") do
      assertEquals(NamesV2.parse(n), Names.parse(n), n)
  }

  test("titles v2: TeX markup") {
    assertEquals(TitlesV2.normalize("$\\alpha$-Stable Processes"), "alpha stable processes")
    assertEquals(TitlesV2.normalize("\\textit{Deep} \\emph{Learning}"), "deep learning")
    assertEquals(TitlesV2.normalize("Profit \\& Loss"), "profit loss")
    assertEquals(TitlesV2.normalize("$O(n \\log n)$ Sorting"), "o n log n sorting")
  }

  test("titles v2 keeps v1 markup and entity handling") {
    assertEquals(TitlesV2.normalize("H<sub>2</sub>O &amp; CO<sub>2</sub>."), "h2o co2")
    assertEquals(
      TitlesV2.normalize("Integration of Identifiers."),
      Titles.normalize("Integration of Identifiers.")
    )
    assertEquals(TitlesV2.normalize("Gar­cia's Method"), "garcias method")
  }

  test("venue tokens drop stop words and numbers") {
    assertEquals(TitlesV2.venueTokens("IEEE ICDE 2023"), Set("ieee", "icde"))
    assertEquals(
      TitlesV2.venueTokens("Proceedings of the VLDB, Vol. 16"),
      Set("proceedings", "vldb", "vol")
    )
    assertEquals(TitlesV2.venueTokens(""), Set.empty[String])
  }
