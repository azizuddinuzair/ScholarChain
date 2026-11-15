package scholarchain.entityresolution

import java.util.Locale

import scholarchain.entityresolution.blocking.{BlockingKeyType, BlockingPolicy}

object Fixtures:
  val Turkish: Locale = Locale.forLanguageTag("tr-TR")

  /** Locales whose case rules differ from the root locale for `I`, `İ`, `ı`, or accented `I`. */
  val SensitiveLocales: Vector[Locale] =
    Vector(Turkish, Locale.forLanguageTag("az-AZ"), Locale.forLanguageTag("lt-LT"), Locale.GERMANY)

  /** The input as a JVM running under `locale` would lowercase or uppercase it. These tests never
    * change the JVM default locale: sbt runs suites of several modules in parallel in one JVM, and
    * a global change would leak into them (core's StableIdsSuite checks the default it restores).
    * Locale independence is shown instead by output invariance under these locale-specific case
    * rewrites, together with the static Locale.ROOT check in PuritySuite.
    */
  def localeVariants(s: String): Vector[String] =
    s +: SensitiveLocales.flatMap(l => Vector(s.toLowerCase(l), s.toUpperCase(l)))

  /** A valid ORCID iD (check character X), also used by the core stable-ID tests. */
  val ValidOrcid = "0000-0002-1694-233X"

  /** The same iD with a wrong check character. */
  val BadChecksumOrcid = "0000-0002-1694-2330"

  def policy(
      version: String = "er-v1",
      maxBlockSize: Int = 12,
      maxSplitInputSize: Int = 1000,
      researcherOrder: Seq[BlockingKeyType] =
        Seq(BlockingKeyType.RESEARCHER_COAUTHOR, BlockingKeyType.RESEARCHER_AFFILIATION),
      workOrder: Seq[BlockingKeyType] =
        Seq(BlockingKeyType.WORK_FULL_TITLE, BlockingKeyType.WORK_VENUE),
      titlePrefixTokens: Int = 4,
      maxCoauthorSegments: Int = 8
  ): BlockingPolicy =
    BlockingPolicy
      .of(
        version,
        maxBlockSize,
        maxSplitInputSize,
        researcherOrder,
        workOrder,
        titlePrefixTokens,
        maxCoauthorSegments
      )
      .fold(
        errs => throw new IllegalArgumentException(errs.map(_.message).mkString("; ")),
        identity
      )
