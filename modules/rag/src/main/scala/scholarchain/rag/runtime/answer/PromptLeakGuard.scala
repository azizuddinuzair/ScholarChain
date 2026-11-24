package scholarchain.rag.runtime.answer

import java.text.Normalizer
import java.util.Locale

import scholarchain.rag.runtime.prompt.{Prompts, VersionedText}

/** PromptLeakGuard (prompt-leak-guard-v1, Phase 14 pre-flight repair, ruling R4 / finding P11-F1):
  * finds runtime prompt text repeated in model output, so that no system-prompt text reaches an
  * answer.
  *
  * The guard holds every run of [[ShingleWords]] consecutive words of the runtime prompt and schema
  * files (the current and the retired versions). A text leaks when it holds one of these runs.
  * Words are compared after NFKC normalization, removal of format characters (zero-width spaces and
  * joiners, so they cannot split a word), and lower-casing; a word is a maximal run of letters and
  * digits, so punctuation, line breaks, and markup between words do not matter. A text with fewer
  * than [[ShingleWords]] words never leaks.
  *
  * Deterministic and pure. Limits: a paraphrase, a translation, a run shorter than [[ShingleWords]]
  * words, or homoglyph letters are not detected.
  */
final class PromptLeakGuard private (shingles: Set[String], val sources: Vector[String]):
  import PromptLeakGuard.*

  /** True when `text` holds a run of [[ShingleWords]] consecutive prompt words. */
  def leaks(text: String): Boolean =
    val w = words(text)
    w.size >= ShingleWords && w
      .sliding(ShingleWords)
      .exists(s => shingles.contains(s.mkString(" ")))

  /** The number of distinct word runs held (for tests and diagnostics). */
  def size: Int = shingles.size

object PromptLeakGuard:
  val Version: String = "prompt-leak-guard-v1"

  /** Words per run. Long enough that ordinary claim wording does not repeat a prompt run by chance,
    * short enough that a quoted prompt sentence is caught.
    */
  val ShingleWords: Int = 8

  private val Word = """[\p{L}\p{N}]+""".r

  /** The normalized words of `text` (see the class documentation). */
  def words(text: String): Vector[String] =
    val nfkc = Normalizer.normalize(Option(text).getOrElse(""), Normalizer.Form.NFKC)
    val noFormat = nfkc.filterNot(ch => Character.getType(ch) == Character.FORMAT)
    Word.findAllIn(noFormat.toLowerCase(Locale.ROOT)).toVector

  /** A guard over the given prompt texts; `sources` names them (versions). */
  def of(texts: Vector[String], sources: Vector[String] = Vector.empty): PromptLeakGuard =
    val runs = texts.flatMap { t =>
      val w = words(t)
      if w.size < ShingleWords then Vector.empty
      else w.sliding(ShingleWords).map(_.mkString(" ")).toVector
    }
    new PromptLeakGuard(runs.toSet, sources)

  private val Root = "/scholarchain/rag/prompts"

  /** Every runtime prompt and schema file packaged in the rag jar: the current and the retired
    * planner and synthesis prompts, and the current and retired output schemas.
    */
  def runtimeTexts: Either[String, Vector[VersionedText]] =
    val prompts =
      (Prompts.PlannerVersion +: Prompts.RetiredPlannerVersions) ++
        (Prompts.SynthesisVersion +: Prompts.RetiredSynthesisVersions)
    val schemas =
      (Prompts.PlanProposalSchemaVersion +: Prompts.RetiredPlanProposalSchemaVersions) :+
        Prompts.AnswerDraftSchemaVersion
    val all = prompts.map(v => v -> s"$Root/runtime/$v.md") ++
      schemas.map(v => v -> s"$Root/schemas/$v.schema.json")
    all.foldLeft(Right(Vector.empty): Either[String, Vector[VersionedText]]) { (acc, x) =>
      acc.flatMap(xs => Prompts.load(x._1, x._2).map(xs :+ _))
    }

  /** The guard over [[runtimeTexts]]. Fails closed: a missing packaged prompt file throws when the
    * guard is first used (verifier construction), so no answer is verified without it.
    */
  lazy val runtime: PromptLeakGuard =
    runtimeTexts match
      case Right(ts) => of(ts.map(_.text), ts.map(_.version))
      case Left(err) => throw IllegalStateException(s"prompt leak guard: $err")
