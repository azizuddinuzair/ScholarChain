package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.ids.CanonicalPair
import scholarchain.core.validation.ValidationError.*

class CanonicalPairSuite extends munit.FunSuite:

  test("an undirected pair is ordered with the lexicographically smaller ID first") {
    assertEquals(CanonicalPair.of(R1, R2), Right((R1, R2)))
    assertEquals(CanonicalPair.of(R2, R1), Right((R1, R2)))
  }

  test("ordering is lexicographic (String.compareTo), not by length") {
    assertEquals(CanonicalPair.of("orcid:z", "openalex:A1"), Right(("openalex:A1", "orcid:z")))
    assertEquals(
      CanonicalPair.of("openalex:A9", "openalex:A10"),
      Right(("openalex:A10", "openalex:A9"))
    )
    // Upper case sorts before lower case under code-unit order.
    assertEquals(CanonicalPair.of("x:a", "x:B"), Right(("x:B", "x:a")))
  }

  test("a self-pair is rejected") {
    assertEquals(CanonicalPair.of(R1, R1), Left(SelfPair("pair", R1)))
  }

  test("check reports non-canonical order and self-pairs and accepts canonical pairs") {
    assertEquals(CanonicalPair.check("f", R1, R2), None)
    assertEquals(CanonicalPair.check("f", R2, R1), Some(NonCanonicalPairOrder("f", R2, R1)))
    assertEquals(CanonicalPair.check("f", R1, R1), Some(SelfPair("f", R1)))
  }
