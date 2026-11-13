package scholarchain.core.ids

import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Canonical ordering of undirected pairs.
  *
  * Rule: an undirected pair `{x, y}` is stored as `(a, b)` with `a < b` under `String.compareTo`
  * (lexicographic by UTF-16 code unit; identical to byte order for the ASCII stable-ID alphabet). A
  * self-pair (`x == y`) is rejected.
  */
object CanonicalPair:
  def of(x: String, y: String): Either[ValidationError, (String, String)] =
    val c = x.compareTo(y)
    if c == 0 then Left(SelfPair("pair", x))
    else if c < 0 then Right((x, y))
    else Right((y, x))

  /** Checks that a stored pair is already canonical. */
  def check(field: String, a: String, b: String): Option[ValidationError] =
    val c = a.compareTo(b)
    if c == 0 then Some(SelfPair(field, a))
    else if c > 0 then Some(NonCanonicalPairOrder(field, a, b))
    else None
