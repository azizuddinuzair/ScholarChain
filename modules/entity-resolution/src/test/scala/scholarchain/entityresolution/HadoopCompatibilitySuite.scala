package scholarchain.entityresolution

import scala.collection.immutable.TreeMap

import scholarchain.core.ids.StableHash
import scholarchain.entityresolution.Fixtures.*
import scholarchain.entityresolution.blocking.*
import scholarchain.entityresolution.features.*
import scholarchain.entityresolution.ids.Identifiers
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.text.TextNormalization
import scholarchain.entityresolution.titles.Titles

/** Freezes the outputs of the version 1 functions that `modules/hadoop` calls (normalization,
  * identifiers, blocking keys, and `mf-v2` features). Phase 5 adds version 2 functions next to
  * them; these must stay byte-for-byte compatible. A change here is a change to the Hadoop job
  * outputs and goes to `hadoop-engineer` (`BLOCKED-ON hadoop-engineer`), never silently.
  */
class HadoopCompatibilitySuite extends munit.FunSuite:

  private val names = Vector(
    "Manish Singh 0001",
    "Singh, Manish",
    "IŞIK İnci",
    "WANG Wei",
    "JP Sartre",
    "Gar­cia-Molina, Héctor",
    "O‘Brien, Pat",
    "Ludwig van Beethoven",
    "J. K. Rowling Jr.",
    ""
  )
  private val titles = Vector(
    "H<sub>2</sub>O &amp; Life.",
    "$\\alpha$-Stable Processes",
    "Is P < NP or P > NP?",
    "Über Gödel​'s Theorem",
    "INTEGRATION OF IDENTIFIERS"
  )
  private val ids = Vector(
    "10.1000/ABC",
    "info:doi/10.1000/abc",
    "https://doi.org/10.1000/abc",
    "arXiv:2101.00001v2",
    "https://openalex.org/W123",
    ValidOrcid,
    "0000 0002 1694 233X"
  )

  private def corpus(): String =
    val p = policy(maxBlockSize = 2)
    val sb = new StringBuilder
    def line(x: Any): Unit = sb.append(x.toString).append('\n')
    for n <- names do
      line(Names.parse(n))
      line(Names.normalizedName(n))
      line(Names.nameKey(n))
      line(TextNormalization.normalize(n))
      line(
        BlockingKeys.researcher(
          ResearcherBlockingInput(n, names, Some("ETH Zurich"), Some(ValidOrcid), Some("A1")),
          p
        )
      )
    for t <- titles do
      line(Titles.normalize(t))
      line(Titles.stripMarkup(t))
      line(Titles.normalizeVenue(t))
      line(
        BlockingKeys.work(
          WorkBlockingInput(t, Some(2020), Some("IEEE ICDE"), Some("10.1000/X"), None, Some("W1")),
          p
        )
      )
    for i <- ids do
      line(Identifiers.doi(i))
      line(Identifiers.arxiv(i))
      line(Identifiers.openAlexWork(i))
      line(Identifiers.orcid(i))
    for a <- names; b <- names.take(4) do
      val f = MatchFeatures.researcher(
        ResearcherFeatureInput(
          "a",
          a,
          Some(ValidOrcid),
          None,
          None,
          Seq("ETH Zurich"),
          names,
          Seq("ICDE"),
          Seq(2020)
        ),
        ResearcherFeatureInput(
          "b",
          b,
          None,
          Some("A1"),
          None,
          Seq("ETH"),
          names.take(3),
          Seq("VLDB"),
          Seq(2010)
        )
      )
      line(TreeMap.from(f.toFeatureMap))
      line(f.primarySimilarity)
    for a <- titles; b <- titles.take(2) do
      val f = MatchFeatures.work(
        WorkFeatureInput(
          "a",
          a,
          Some(2020),
          Some("ICDE"),
          Some("10.48550/arXiv.2101.00001"),
          None,
          None,
          Some("conf/a/1"),
          names
        ),
        WorkFeatureInput(
          "b",
          b,
          Some(2021),
          Some("ICDE"),
          Some("10.1000/x"),
          Some("2101.00001"),
          Some("W2"),
          None,
          names.take(2)
        )
      )
      line(TreeMap.from(f.toFeatureMap))
      line(f.primarySimilarity)
    line(MatchFeatures.FeatureSetVersion)
    sb.toString

  test("outputs of the functions modules/hadoop calls are unchanged") {
    assertEquals(StableHash.plainSha256(corpus()), FrozenDigest)
  }

  /** SHA-256 of the corpus outputs, taken from the Phase 4 functions before Phase 5 added code. */
  private val FrozenDigest = "8c54bb936ef67ad348e51c3a226abfe759a3512d01e9dd5ee5c1a0e3ccae8b76"
