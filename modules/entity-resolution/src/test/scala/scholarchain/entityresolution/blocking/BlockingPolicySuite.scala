package scholarchain.entityresolution.blocking

import scholarchain.entityresolution.Fixtures.*

class BlockingPolicySuite extends munit.FunSuite:
  import BlockingKeyType.*

  test("a valid policy is accepted") {
    val p = policy()
    assertEquals(p.policyVersion, "er-v1")
    assertEquals(
      p.fallbacksFor(RESEARCHER_NAME),
      Vector(RESEARCHER_COAUTHOR, RESEARCHER_AFFILIATION)
    )
    assertEquals(p.fallbacksFor(WORK_TITLE_YEAR), Vector(WORK_FULL_TITLE, WORK_VENUE))
    assertEquals(p.fallbacksFor(RESEARCHER_ORCID), Vector.empty, "exact-ID keys are never split")
    assertEquals(p.fallbacksFor(RESEARCHER_COAUTHOR), Vector.empty)
  }

  test("every invalid parameter is reported together") {
    val result = BlockingPolicy.of(
      policyVersion = "ER V1",
      maxBlockSize = 1,
      maxSplitInputSize = 0,
      researcherFallbackOrder = Seq(WORK_VENUE, RESEARCHER_NAME),
      workFallbackOrder = Seq(WORK_VENUE, WORK_VENUE),
      titlePrefixTokens = 0,
      maxCoauthorSegments = 65
    )
    val errors = result.left.toOption.get
    val fields = errors.map(_.message.takeWhile(_ != ':')).distinct
    assertEquals(
      fields.toSet,
      Set(
        "policyVersion",
        "maxBlockSize",
        "maxSplitInputSize",
        "researcherFallbackOrder",
        "workFallbackOrder",
        "titlePrefixTokens",
        "maxCoauthorSegments"
      )
    )
  }

  test("range boundaries") {
    assert(BlockingPolicy.of("er-v1", 2, 2, Nil, Nil, 1, 1).isRight)
    assert(BlockingPolicy.of("er-v1", 100000, 10000000, Nil, Nil, 20, 64).isRight)
    assert(BlockingPolicy.of("er-v1", 100001, 10000000, Nil, Nil, 20, 64).isLeft)
    assert(BlockingPolicy.of("er-v1", 10, 10000001, Nil, Nil, 4, 8).isLeft)
    assert(BlockingPolicy.of("er-v1", 10, 9, Nil, Nil, 4, 8).isLeft)
  }

  test("fallback order parsing from configuration text") {
    assertEquals(
      BlockingPolicy.parseOrder("f", " RESEARCHER_COAUTHOR , RESEARCHER_AFFILIATION "),
      Right(Vector(RESEARCHER_COAUTHOR, RESEARCHER_AFFILIATION))
    )
    assertEquals(BlockingPolicy.parseOrder("f", ""), Right(Vector.empty))
    assert(BlockingPolicy.parseOrder("f", "RESEARCHER_COAUTHOR,NOPE").isLeft)
  }
