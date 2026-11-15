package scholarchain.entityresolution

import java.util.Locale

import scholarchain.entityresolution.Fixtures.*
import scholarchain.entityresolution.blocking.*
import scholarchain.entityresolution.features.*
import scholarchain.entityresolution.ids.Identifiers
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.titles.Titles

/** Every public function gives identical output across repeated calls, and keys and features do not
  * change under locale-specific case rules (see Fixtures.localeVariants; this suite never changes
  * the JVM default locale).
  */
class DeterminismSuite extends munit.FunSuite:

  private val names =
    Vector("IŞIK İnci", "Işık, İnci", "Manish Singh 0001", "José Müller", "Iñigo Iturbe")
  private val titles = Vector("INTEGRATION OF IDENTIFIERS", "H<sub>2</sub>O İçin", "Über Gödel.")

  private def everything(): Vector[Any] =
    val p = policy(maxBlockSize = 2)
    val researchers = names.map(n =>
      BlockingKeys.researcher(
        ResearcherBlockingInput(
          n,
          names,
          Some("ISTANBUL TEKNIK UNIVERSITESI"),
          Some(ValidOrcid),
          Some("A1")
        ),
        p
      )
    )
    val works = titles.map(t =>
      BlockingKeys.work(
        WorkBlockingInput(
          t,
          Some(2020),
          Some("IEEE ICDE"),
          Some("10.1109/IGARSS.2023.1"),
          Some("arXiv:2101.00001"),
          Some("W1")
        ),
        p
      )
    )
    val members = names.zipWithIndex.map((n, i) =>
      (s"id$i", ResearcherBlockingInput("Ismail Ilhan", Seq(n), None, None, None))
    )
    val key = BlockingKeys.researcher(members.head._2, p).primary.get
    val planned =
      BlockSplitter.plan(key, members, p)(_._1, m => BlockingKeys.researcher(m._2, p).refinements)
    val rf = MatchFeatures
      .researcher(
        ResearcherFeatureInput(
          "a",
          names(0),
          Some(ValidOrcid),
          None,
          None,
          Seq("ITU"),
          names,
          Seq("ICDE"),
          Seq(2001)
        ),
        ResearcherFeatureInput(
          "b",
          names(1),
          None,
          None,
          None,
          Seq("İTÜ"),
          names.reverse,
          Seq("icde"),
          Seq(2003)
        )
      )
      .toFeatureMap
    val wf = MatchFeatures
      .work(
        WorkFeatureInput(
          "a",
          titles(0),
          Some(2020),
          Some("ICDE"),
          Some("10.1109/IGARSS.2023.1"),
          None,
          None,
          None,
          names
        ),
        WorkFeatureInput(
          "b",
          titles(0).toLowerCase(Locale.ROOT),
          Some(2021),
          Some("icde"),
          Some("10.1109/igarss.2023.1"),
          None,
          None,
          None,
          names
        )
      )
      .toFeatureMap
    Vector(
      names.map(Names.parse),
      names.map(Names.nameKey),
      titles.map(Titles.normalize),
      Identifiers.doi("10.1109/IGARSS52108.2023.10281729"),
      Identifiers.orcid("0000-0002-1694-233x"),
      researchers,
      works,
      planned,
      rf.toVector.sorted,
      wf.toVector.sorted
    )

  test("identical output across repeated calls") {
    val first = everything()
    (1 to 3).foreach(_ => assertEquals(everything(), first))
  }

  test(
    "keys and features are invariant under Turkish, Azerbaijani, Lithuanian, German case rules"
  ) {
    val p = policy()
    names.foreach { n =>
      val keys = localeVariants(n)
        .map(v => BlockingKeys.researcher(ResearcherBlockingInput(v, Nil, None, None, None), p))
        .map(_.primary)
        .distinct
      assertEquals(keys.size, 1, s"researcher key variants for '$n': $keys")
    }
    titles.foreach { t =>
      val keys = localeVariants(t)
        .map(v => BlockingKeys.work(WorkBlockingInput(v, Some(2020), None, None, None, None), p))
        .map(ks => (ks.primary, ks.refinements))
        .distinct
      assertEquals(keys.size, 1, s"work key variants for '$t': $keys")
      localeVariants(t).foreach { v =>
        val f = MatchFeatures.work(
          WorkFeatureInput("a", t, None, None, None, None, None, None, Nil),
          WorkFeatureInput("b", v, None, None, None, None, None, None, Nil)
        )
        assertEquals(f.titleExact, Some(true), s"'$t' vs '$v'")
      }
    }
  }

  test("Turkish dotted and dotless I produce the same researcher key") {
    val p = policy()
    def key(n: String) =
      BlockingKeys
        .researcher(ResearcherBlockingInput(n, Nil, None, None, None), p)
        .primary
        .map(_.render)
    val expected = Some("er-v1/RN/isik|i")
    Vector("İsmail Işık", "ISMAIL ISIK", "ismail ışık", "Işık, İsmail")
      .flatMap(localeVariants)
      .foreach(n => assertEquals(key(n), expected, n))
  }
