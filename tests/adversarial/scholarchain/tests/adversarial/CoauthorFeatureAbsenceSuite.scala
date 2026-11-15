package scholarchain.tests.adversarial

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.hadoop.common.OutputNames

/** A missing coauthor feature versus a true zero (Phase 4 repair 04 step 6, regression case for the
  * step 2 absent-feature encoding). In J06 researcher candidates, `coauthor_jaccard` and
  * `shared_coauthor_count` are absent when either side has no known coauthor set (a single-author
  * work, or a mention on a work above `giantTeamThreshold`, which carries no coauthor names), and
  * 0.0 only when both coauthor sets are known and disjoint. Behaviour under test: J05 and J06
  * (`hadoop-engineer`), calling `MatchFeatures.researcher` (`entity-resolution-engineer`).
  */
class CoauthorFeatureAbsenceSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val coauthorFeatures = Vector("coauthor_jaccard", "shared_coauthor_count")

  test("J06: coauthor features are absent without a known coauthor set, 0.0 only when disjoint") {
    val root = workDir("coauthor-absence")
    val file = write(
      root.resolve("coauthors.xml"),
      dblpDoc(
        "UTF-8",
        Seq(
          // Single-author works: no coauthor set.
          article("journals/co/Solo20", "Solo work one", Seq("Ann Lee")),
          article("journals/co/Solo21", "Solo work two", Seq("Ann Lee")),
          // Known, disjoint coauthor sets.
          article("journals/co/Bo20", "With Bo", Seq("Ann Lee", "Bo Kim")),
          article("journals/co/Cy20", "With Cy", Seq("Ann Lee", "Cy Park")),
          // Known, shared coauthor set.
          article("journals/co/Bo21", "With Bo again", Seq("Ann Lee", "Bo Kim")),
          // Above giantTeamThreshold (3): the mention carries no coauthor names, although Bo Kim
          // is on the work.
          article(
            "journals/co/Giant20",
            "Giant team",
            Seq("Ann Lee", "Bo Kim", "Cy Park", "Di Ng")
          )
        )
      )
    )
    val s = settings(giant = 3)
    runJ01(root, s, file)
    runJ05(root, s)
    val r06 = runJ06(root, s)
    val cands = records[MatchCandidate](r06.c, new HPath(r06.dir, OutputNames.Candidates))
    def ann(key: String) = MentionId.of(SourceType.DBLP, key, 0)
    val byPair = cands
      .filter(_.entityKind == MatchEntityKind.RESEARCHER)
      .map(c => Set(c.sourceId, c.targetId) -> c)
      .toMap
    def features(k1: String, k2: String): Map[String, Double] =
      byPair
        .getOrElse(
          Set(ann(s"journals/co/$k1"), ann(s"journals/co/$k2")),
          fail(s"no candidate for Ann Lee on $k1 and $k2; pairs: ${byPair.keys}")
        )
        .features

    def absent(k1: String, k2: String): Unit =
      val f = features(k1, k2)
      coauthorFeatures.foreach(n => assert(!f.contains(n), s"$k1/$k2: $n present in $f"))
      // The other researcher features are still there: absence is per feature, not per record.
      assert(f.nonEmpty, s"$k1/$k2: empty feature map")

    absent("Solo20", "Solo21") // neither side has coauthors
    absent("Solo20", "Bo20") // one side has none
    absent("Giant20", "Bo20") // giant team: unknown, even though Bo Kim is on both works
    absent("Giant20", "Solo20")

    val disjoint = features("Bo20", "Cy20")
    assertEquals(disjoint.get("shared_coauthor_count"), Some(0.0), disjoint.toString)
    assertEquals(disjoint.get("coauthor_jaccard"), Some(0.0), disjoint.toString)

    val shared = features("Bo20", "Bo21")
    assertEquals(shared.get("shared_coauthor_count"), Some(1.0), shared.toString)
    assertEquals(shared.get("coauthor_jaccard"), Some(1.0), shared.toString)

    // Every feature value present is a finite number (absence is never encoded as NaN or -1).
    cands.foreach { c =>
      c.features.foreach { (n, v) =>
        assert(!v.isNaN && !v.isInfinite, s"$n = $v in ${c.sourceId}/${c.targetId}")
        if coauthorFeatures.contains(n) then assert(v >= 0.0, s"$n = $v")
      }
    }
  }
