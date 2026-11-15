package scholarchain.entityresolution.features

/** Deterministic string and set similarity measures, each in [0, 1]. Strings are compared by
  * Unicode code point.
  */
object Similarity:

  /** Jaro similarity. Two empty strings give 1.0; one empty string gives 0.0. */
  def jaro(a: String, b: String): Double =
    val s = a.codePoints().toArray
    val t = b.codePoints().toArray
    if s.isEmpty && t.isEmpty then 1.0
    else if s.isEmpty || t.isEmpty then 0.0
    else
      val window = math.max(0, math.max(s.length, t.length) / 2 - 1)
      val sMatched = new Array[Boolean](s.length)
      val tMatched = new Array[Boolean](t.length)
      var matches = 0
      for i <- s.indices do
        val lo = math.max(0, i - window)
        val hi = math.min(t.length - 1, i + window)
        var j = lo
        while j <= hi do
          if !tMatched(j) && s(i) == t(j) then
            sMatched(i) = true
            tMatched(j) = true
            matches += 1
            j = hi + 1
          else j += 1
      if matches == 0 then 0.0
      else
        var transpositions = 0
        var k = 0
        for i <- s.indices if sMatched(i) do
          while !tMatched(k) do k += 1
          if s(i) != t(k) then transpositions += 1
          k += 1
        val m = matches.toDouble
        (m / s.length + m / t.length + (m - transpositions / 2.0) / m) / 3.0

  /** Jaro-Winkler similarity with prefix scale 0.1 and a common prefix of at most 4 code points. */
  def jaroWinkler(a: String, b: String): Double =
    val j = jaro(a, b)
    val s = a.codePoints().toArray
    val t = b.codePoints().toArray
    var prefix = 0
    while prefix < 4 && prefix < s.length && prefix < t.length && s(prefix) == t(prefix) do
      prefix += 1
    math.min(1.0, j + prefix * 0.1 * (1.0 - j))

  /** Jaccard similarity |A ∩ B| / |A ∪ B|, or None when either set is empty (unknown, not zero). */
  def jaccard[T](a: Set[T], b: Set[T]): Option[Double] =
    if a.isEmpty || b.isEmpty then None
    else Some((a intersect b).size.toDouble / (a union b).size.toDouble)

  /** Smallest |x - y| over x in `a` and y in `b`, or None when either is empty. */
  def minAbsDifference(a: Seq[Int], b: Seq[Int]): Option[Int] =
    if a.isEmpty || b.isEmpty then None
    else
      val xs = a.distinct.sorted
      val ys = b.distinct.sorted
      var i = 0
      var j = 0
      var best = Int.MaxValue
      while i < xs.length && j < ys.length do
        val d = math.abs(xs(i).toLong - ys(j).toLong)
        if d < best then best = d.toInt
        if xs(i) < ys(j) then i += 1 else j += 1
      Some(best)
