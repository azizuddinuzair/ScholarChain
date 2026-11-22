package scholarchain.rag.runtime.answer

import java.util.regex.Pattern

import scala.util.Try

/** The factual tokens of a text, as the claim verifier sees them (fact-tokens-v3).
  *
  * @param ids
  *   entity identifiers (researcher, work, community, component, venue, and other namespaced IDs:
  *   `sc:`, `orcid:`, `doi:`, `dblp:`, `dblp-venue:`, `arxiv:`, `openalex:`), in text order. A bare
  *   namespace prefix (`orcid:`, and since v6 `sc:researcher`) is not an ID.
  * @param windows
  *   window IDs: the configured windows and anything of the form `yNNNN-NNNN`, in text order.
  * @param numbers
  *   decimal numbers (including years) in canonical form (no trailing zeros, plain notation), in
  *   text order. Digits inside identifiers, window IDs, and words (for example `hop1`) are not
  *   numbers.
  */
final case class FactTokens(ids: Vector[String], windows: Vector[String], numbers: Vector[String]):
  def ++(o: FactTokens): FactTokens =
    FactTokens(ids ++ o.ids, windows ++ o.windows, numbers ++ o.numbers)

/** One token of a claim text with its start offset (offsets are those of the original text). */
final case class Tok(value: String, start: Int)

/** One ranking expression of a claim text (fact-tokens-v4): the ranking word (`top`, `rank`,
  * `ranked`, `ranks`, `ranking`, `number`, `no.`, or `#`), the position it states when one follows
  * it directly (`ranked 2`, `ranked first`, `rank=1`, `top 3`, `#2`, `number one`, `No. 1`), its
  * offset, and (v4) the offset of the stated position. A bare `top` states position 1. `top N`
  * states a bound (rank at most N, [[isTopBound]]); every other form states one position.
  */
final case class RankTok(
    word: String,
    value: Option[String],
    start: Int,
    valueStart: Option[Int] = None
):
  def position: Option[String] = value.orElse(Option.when(word == "top")("1"))

  /** H11: `top N` (`in the top 3`): any stored rank from 1 to N satisfies it. */
  def isTopBound: Boolean = word == "top" && value.isDefined

/** The positioned tokens of a claim text (fact-tokens-v4).
  *
  * @param windows
  *   window IDs (as in [[FactTokens]]) and (v4) the windows the text names by label or years: a
  *   configured window ID with its hyphens written as spaces (`all years`), or a year range equal
  *   to a configured window's start and end years (`2005-2014`, `2005 to 2014`, `between 2005 and
  *   2014`). The years of such a range are a window reference, not numbers.
  * @param numbers
  *   digit numbers (canonical form) and spelled cardinals converted to digits (`twelve` -> `12`,
  *   `twenty-one` -> `21`, `a dozen` -> `12`, `two hundred` -> `200`, `twice` -> `2`), in text
  *   order. Every one must be covered by a graph assertion value.
  * @param ordinals
  *   ordinals as their position (`first` .. `tenth`, `1st`, `2nd`, `11th`, ...): `first` -> `1`.
  *   Each must be covered by a rank-field assertion (the ordering evidence).
  * @param vague
  *   indefinite magnitude words (`dozens`, `hundreds`, `thousands`, `million`, ...): numeric, but
  *   no stored value can cover them.
  * @param rankPhrases
  *   ranking words (`top`, `rank`, `ranked`, `ranks`, `ranking`, `#N`): the claim must assert a
  *   rank from the ordering evidence.
  * @param ranks
  *   (v3) every ranking expression with the position it states ([[RankTok]]): the ranking words
  *   above plus `number` followed by a cardinal (`number one`) and (v4) `No.` followed by digits
  *   (`No. 1`, `no.2`). The verifier checks each stated position against the ordering evidence.
  */
final case class TextTokens(
    ids: Vector[Tok],
    windows: Vector[Tok],
    numbers: Vector[Tok],
    ordinals: Vector[Tok],
    vague: Vector[Tok],
    rankPhrases: Vector[Tok],
    ranks: Vector[RankTok] = Vector.empty
)

object FactTokens:
  /** v6 (repair 05): a bare ID namespace prefix is not an ID token ([[isBareIdPrefix]]). */
  val Version: String = "fact-tokens-v6"

  /** v4 (H11): `No.` followed by digits (`No. 1`, `No.1`) states that position. */
  private val NoRank = """(?<![\p{L}\p{N}_])no\.\s?(\d+)(?![\p{L}\p{N}_])""".r

  /** v4 (H9): a year range (`2005-2014`, `2005 – 2014`, `2005 to 2014`, `2005 and 2014`). v5 (B2):
    * the `and` form counts only after `between` ([[BetweenBefore]]).
    */
  private val YearRange =
    ("""(?<![\p{L}\p{N}_.\-])(\d{4})(?:\s*[\-–—]\s*|\s+(?:to|through|thru|until|and)\s+)""" +
      """(\d{4})(?![\p{L}\p{N}_]|\.\d)""").r

  /** v5 (B2): the text right before a year range joined by `and` (`between 2005 and 2014`). */
  private val BetweenBefore = """(?i)\bbetween\s+$""".r

  /** What may stand between a ranking word and the position it states: `=`, `:`, `#`, spaces, and
    * at most one of `at`, `as`, `no`, `number` (`ranked at 2`, `rank no. 1`, `ranked number 2`).
    */
  private val RankGap = """[\s=:#]*(?:(?:at|as|no|number)\.?[\s=:#]*)?""".r

  val empty: FactTokens = FactTokens(Vector.empty, Vector.empty, Vector.empty)

  private val EvidenceId = """sc:evidence:[0-9a-f]{64}""".r

  private val EntityId =
    """(?<![\p{L}\p{N}_:])(?:sc|orcid|doi|dblp|dblp-venue|arxiv|openalex):[^\s,;()<>"'\[\]{}|]+""".r

  private val GenericWindow = """(?<![\p{L}\p{N}_\-])y\d{4}-\d{4}(?![\p{L}\p{N}_\-])""".r

  private val Number = """(?<![\p{L}\p{N}_.])\d+(?:\.\d+)?(?![\p{L}\p{N}_]|\.\d)""".r

  private val DigitOrdinal = """(?<![\p{L}\p{N}_.])(\d+)(?:st|nd|rd|th)(?![\p{L}\p{N}_])""".r

  private val HashRank = """(?<![\p{L}\p{N}_])#\s?(\d+)(?![\p{L}\p{N}_])""".r

  /** Lower-case words not glued to letters, digits, or `_` (so enum values such as `UNIQUE_MATCH`
    * and field names such as `firstCollaborationYear` are not words here).
    */
  private val Word = """(?<![\p{L}\p{N}_])[a-z]+(?![\p{L}\p{N}_])""".r

  val Units: Map[String, Int] = Vector(
    "zero",
    "one",
    "two",
    "three",
    "four",
    "five",
    "six",
    "seven",
    "eight",
    "nine",
    "ten",
    "eleven",
    "twelve",
    "thirteen",
    "fourteen",
    "fifteen",
    "sixteen",
    "seventeen",
    "eighteen",
    "nineteen"
  ).zipWithIndex.toMap

  val Tens: Map[String, Int] = Map(
    "twenty" -> 20,
    "thirty" -> 30,
    "forty" -> 40,
    "fifty" -> 50,
    "sixty" -> 60,
    "seventy" -> 70,
    "eighty" -> 80,
    "ninety" -> 90
  )

  /** Multiplicative words; alone (or after `a`) they are their own value. */
  val Multipliers: Map[String, Int] = Map("dozen" -> 12, "hundred" -> 100, "thousand" -> 1000)

  /** Count adverbs. */
  val Adverbs: Map[String, Int] = Map("twice" -> 2, "thrice" -> 3)

  val Ordinals: Map[String, Int] = Vector(
    "first",
    "second",
    "third",
    "fourth",
    "fifth",
    "sixth",
    "seventh",
    "eighth",
    "ninth",
    "tenth"
  ).zipWithIndex.map((w, i) => w -> (i + 1)).toMap

  val VagueWords: Set[String] =
    Set("dozens", "hundreds", "thousands", "million", "millions", "billion", "billions")

  val RankWords: Set[String] = Set("top", "rank", "ranked", "ranks", "ranking")

  /** Canonical form of a decimal string: plain notation without trailing zeros (so `5.0` and `5`
    * are one value), or the text itself when it is not a decimal.
    */
  def canonicalNumber(s: String): String =
    Try(BigDecimal(s).bigDecimal.stripTrailingZeros.toPlainString).getOrElse(s)

  private def mask(text: String, start: Int, end: Int): String =
    text.substring(0, start) + (" " * (end - start)) + text.substring(end)

  private def trimId(s: String): String = s.reverse.dropWhile(c => c == '.' || c == ':').reverse

  /** The kinds of ScholarChain IDs (`sc:<kind>:...`, the core ID forms). */
  val ScholarChainIdKinds: Set[String] = Set(
    "researcher",
    "mention",
    "coauthor-edge",
    "chunk",
    "graph-edge",
    "evidence",
    "evidence-bundle",
    "run",
    "source-author-profile",
    "work-text",
    "component",
    "community",
    "path-evidence",
    "researcher-metrics",
    "neptune-rel",
    "vector"
  )

  /** v6 (repair 05): a bare ID namespace prefix (`sc:researcher`, `sc:community`: `sc:` and a
    * ScholarChain ID kind with nothing after it) names no entity, so it is not an ID token. Every
    * ScholarChain ID has a value after its kind (`sc:researcher:<version>:<hash>`), and any other
    * `sc:` text (`sc:researcher:v1`, `sc:ada`) stays an ID token that must be covered.
    */
  def isBareIdPrefix(id: String): Boolean =
    id.startsWith("sc:") && ScholarChainIdKinds.contains(id.stripPrefix("sc:"))

  /** Masks evidence IDs, entity IDs, and windows; returns the masked text (same length) and the
    * positioned IDs and windows.
    */
  private def maskStructured(
      text: String,
      windowIds: Set[String]
  ): (String, Vector[Tok], Vector[Tok]) =
    var t = EvidenceId.replaceAllIn(text, m => " " * m.matched.length)
    val ids = Vector.newBuilder[Tok]
    EntityId.findAllMatchIn(t).toVector.foreach { m =>
      val id = trimId(m.matched)
      if id.contains(':') && !id.endsWith(":") && !isBareIdPrefix(id) then ids += Tok(id, m.start)
    }
    EntityId.findAllMatchIn(t).toVector.reverse.foreach(m => t = mask(t, m.start, m.end))
    val windows = Vector.newBuilder[Tok]
    val configured = windowIds.toVector.filter(_.nonEmpty).sortBy(w => (-w.length, w))
    configured.foreach { w =>
      val p =
        ("(?<![\\p{L}\\p{N}_\\-])" + Pattern.quote(w) + "(?![\\p{L}\\p{N}_\\-])").r
      p.findAllMatchIn(t).toVector.reverse.foreach { m =>
        windows += Tok(w, m.start)
        t = mask(t, m.start, m.end)
      }
    }
    GenericWindow.findAllMatchIn(t).toVector.reverse.foreach { m =>
      windows += Tok(m.matched, m.start)
      t = mask(t, m.start, m.end)
    }
    (t, ids.result().sortBy(_.start), windows.result().sortBy(_.start))

  /** Extracts the digit tokens of `text` (used for claim texts and for assertion values). Evidence
    * IDs (citations, not facts) are ignored.
    */
  def extract(text: String, windowIds: Set[String]): FactTokens =
    if text == null || text.isEmpty then empty
    else
      val (t, ids, windows) = maskStructured(text, windowIds)
      val numbers = Number.findAllMatchIn(t).map(m => canonicalNumber(m.matched)).toVector
      FactTokens(ids.map(_.value), windows.map(_.value), numbers)

  /** Positioned tokens of a claim text, including numbers in words, ordinals, and ranking phrases.
    * `protectedSpans` (asserted text values and resolved display names) are blanked before words
    * are read, so a stored title or name that holds a number word is not read as a number.
    * `windowYears` (v4: the configured start and end year of each window) lets a year range name
    * its window.
    */
  def analyze(
      text: String,
      windowIds: Set[String],
      protectedSpans: Vector[String],
      windowYears: Map[String, (Int, Int)] = Map.empty
  ): TextTokens =
    if text == null || text.isEmpty then
      TextTokens(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty)
    else
      val (masked, ids, idWindows) = maskStructured(text, windowIds)
      val ordinals = Vector.newBuilder[Tok]
      val rank = Vector.newBuilder[Tok]
      var t = masked
      // Protected spans (each holds a letter) are blanked, same length, so offsets stay.
      protectedSpans
        .filter(s => s != null && s.trim.length >= 3 && s.exists(_.isLetter))
        .sortBy(-_.length)
        .foreach { s =>
          val p = ("(?iu)(?<![\\p{L}\\p{N}_])" + Pattern.quote(s) + "(?![\\p{L}\\p{N}_])").r
          p.findAllMatchIn(t).toVector.reverse.foreach(m => t = mask(t, m.start, m.end))
        }
      // v4 (H9): windows named by label (`all years`) or by their configured years.
      val named = Vector.newBuilder[Tok]
      (windowIds ++ windowYears.keySet).toVector
        .filter(_.contains('-'))
        .sortBy(w => (-w.length, w))
        .foreach { id =>
          val parts = id.split('-').toVector.filter(_.nonEmpty)
          if parts.size > 1 then
            val p = ("(?iu)(?<![\\p{L}\\p{N}_\\-])" + parts.map(Pattern.quote).mkString("\\s+") +
              "(?![\\p{L}\\p{N}_\\-])").r
            p.findAllMatchIn(t).toVector.reverse.foreach { m =>
              named += Tok(id, m.start)
              t = mask(t, m.start, m.end)
            }
        }
      ("(?i)" + YearRange.regex).r.findAllMatchIn(t).toVector.reverse.foreach { m =>
        val years = (m.group(1).toInt, m.group(2).toInt)
        // v5 (B2): `and` joins a range only after `between` (`between 2015 and 2026`); a bare
        // `2015 and 2026` lists two years, which stay numbers.
        val andJoined = t.substring(m.end(1), m.start(2)).trim.equalsIgnoreCase("and")
        val rangeOk = !andJoined || BetweenBefore.findFirstIn(t.substring(0, m.start)).isDefined
        windowYears.toVector
          .filter(_._2 == years)
          .map(_._1)
          .sorted
          .headOption
          .filter(_ => rangeOk)
          .foreach { id =>
            named += Tok(id, m.start)
            t = mask(t, m.start, m.end)
          }
      }
      val windows = (idWindows ++ named.result()).sortBy(_.start)
      DigitOrdinal.findAllMatchIn(t).toVector.reverse.foreach { m =>
        ordinals += Tok(canonicalNumber(m.group(1)), m.start)
        t = mask(t, m.start, m.end)
      }
      HashRank.findAllMatchIn(t).toVector.foreach(m => rank += Tok("#", m.start))
      val digits =
        Number.findAllMatchIn(t).map(m => Tok(canonicalNumber(m.matched), m.start)).toVector
      // Words: lower case of the masked text. Only ASCII letters form number words, so the
      // lower-case text keeps the offsets of the original.
      val w = t.map(c => if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
      val words = Word.findAllMatchIn(w).toVector
      val spelled = Vector.newBuilder[Tok]
      val vague = Vector.newBuilder[Tok]
      def gapIs(i: Int, ok: String => Boolean): Boolean =
        i + 1 < words.size && ok(w.substring(words(i).end, words(i + 1).start))
      val space: String => Boolean = g => g.nonEmpty && g.forall(_.isWhitespace)
      val spaceOrHyphen: String => Boolean = g => g.trim == "-" || space(g)
      var i = 0
      while i < words.size do
        val word = words(i).matched
        val start = words(i).start
        def next: Option[String] = Option.when(i + 1 < words.size)(words(i + 1).matched)
        val cardinal: Option[(Int, Int)] =
          Tens.get(word) match
            case Some(t10) =>
              next.flatMap(Units.get).filter(u => u >= 1 && u <= 9 && gapIs(i, spaceOrHyphen)) match
                case Some(u) => Some((t10 + u, 2))
                case None    => Some((t10, 1))
            case None => Units.get(word).map(u => (u, 1))
        cardinal match
          case Some((v, used)) =>
            val j = i + used - 1
            val mult = Option
              .when(j + 1 < words.size && gapIs(j, space))(words(j + 1).matched)
              .flatMap(Multipliers.get)
            mult match
              case Some(m) =>
                spelled += Tok((v.toLong * m).toString, start)
                i += used + 1
              case None =>
                spelled += Tok(v.toString, start)
                i += used
          case None =>
            if Multipliers.contains(word) then spelled += Tok(Multipliers(word).toString, start)
            else if Adverbs.contains(word) then spelled += Tok(Adverbs(word).toString, start)
            else if Ordinals.contains(word) then ordinals += Tok(Ordinals(word).toString, start)
            else if VagueWords.contains(word) then vague += Tok(word, start)
            if RankWords.contains(word) then rank += Tok(word, start)
            i += 1
      val numbers = (digits ++ spelled.result()).sortBy(_.start)
      val ords = ordinals.result().sortBy(_.start)
      // v3: the position each ranking expression states (the number or ordinal right after it).
      val positions = (numbers ++ ords).sortBy(_.start)
      def stated(end: Int): Option[Tok] =
        positions.find(_.start >= end).filter(p => RankGap.matches(w.substring(end, p.start)))
      val rankWords = words
        .filter(m => RankWords.contains(m.matched))
        .map { m =>
          val s = stated(m.end)
          RankTok(m.matched, s.map(_.value), m.start, s.map(_.start))
        }
      val numberWords = words
        .filter(_.matched == "number")
        .flatMap(m =>
          positions
            .find(_.start >= m.end)
            .filter(p => numbers.contains(p) && space(w.substring(m.end, p.start)))
            .map(p => RankTok("number", Some(p.value), m.start, Some(p.start)))
        )
      val hashes = HashRank
        .findAllMatchIn(t)
        .map(m => RankTok("#", Some(canonicalNumber(m.group(1))), m.start, Some(m.start(1))))
        .toVector
      // v4 (H11): `No. 1` outside a ranking phrase is a rank expression too.
      val nos = NoRank
        .findAllMatchIn(w)
        .map(m => RankTok("no.", Some(canonicalNumber(m.group(1))), m.start, Some(m.start(1))))
        .toVector
      TextTokens(
        ids,
        windows,
        numbers,
        ords,
        vague.result().sortBy(_.start),
        rank.result().sortBy(_.start),
        (rankWords ++ numberWords ++ hashes ++ nos).sortBy(_.start)
      )
