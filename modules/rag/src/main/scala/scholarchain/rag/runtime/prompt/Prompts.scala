package scholarchain.rag.runtime.prompt

import java.nio.charset.StandardCharsets

import scala.util.Using

import scholarchain.core.ids.StableHash

/** One versioned prompt or schema file, as packaged in the rag jar.
  *
  * @param version
  *   the version recorded with every plan, answer, and audit record (for example `planner-v2`).
  * @param sha256
  *   SHA-256 (hex) of the exact text, so a changed file without a version bump is detectable.
  */
final case class VersionedText(version: String, resource: String, text: String, sha256: String)

/** The runtime prompts and output schemas. The canonical copies live in `prompts/runtime/` and
  * `prompts/schemas/`; the copies under `modules/rag/src/main/resources/scholarchain/rag/prompts/`
  * are packaged into the jar, and a test requires both to be byte-identical.
  *
  * A versioned file is never edited after use: a material change gets a new versioned file.
  * planner-v2 and plan-proposal-v2 (query-plan-v3 analysis flags and secondary orderings) replace
  * planner-v1 and plan-proposal-v1, which stay on disk unchanged as the retired versions.
  */
object Prompts:
  val PlannerVersion: String = "planner-v2"
  val PlanProposalSchemaVersion: String = "plan-proposal-v2"

  /** Retired versions, kept unchanged on disk and in the jar (a test keeps their copies equal). */
  val RetiredPlannerVersions: Vector[String] = Vector("planner-v1")
  val RetiredPlanProposalSchemaVersions: Vector[String] = Vector("plan-proposal-v1")

  private val Root = "/scholarchain/rag/prompts"

  val PlannerResource: String = s"$Root/runtime/$PlannerVersion.md"
  val PlanProposalSchemaResource: String = s"$Root/schemas/$PlanProposalSchemaVersion.schema.json"

  def load(version: String, resource: String): Either[String, VersionedText] =
    Option(getClass.getResourceAsStream(resource)) match
      case None     => Left(s"prompt resource $resource is missing from the classpath")
      case Some(in) =>
        val text = Using.resource(in)(s => String(s.readAllBytes(), StandardCharsets.UTF_8))
        Right(VersionedText(version, resource, text, StableHash.plainSha256(text)))

  lazy val planner: Either[String, VersionedText] = load(PlannerVersion, PlannerResource)

  lazy val planProposalSchema: Either[String, VersionedText] =
    load(PlanProposalSchemaVersion, PlanProposalSchemaResource)

  /** Answer synthesis (Phase 9 step 4b): the synthesis prompt and the JSON schema of its output,
    * answer-draft-v1 (the core `AnswerDraft` record; the file version equals the record version).
    * synthesis-v2 (repair 01: digits only, subject binding, direct collaboration only from coauthor
    * edges, unresolved names never named) replaces synthesis-v1, which stays on disk unchanged as
    * the retired version. synthesis-v3 (repair 03, H10: digits, one window per claim, ranks only
    * from the plan's primary ordering, coauthorRank only in pair claims, the strict list form)
    * replaces synthesis-v2, retired unchanged. synthesis-v4 (repair 05: at most 8 compact claims,
    * digits only with no number words, every year or window mentioned asserted, no bare ID
    * prefixes) replaces synthesis-v3, retired unchanged. The output schema is unchanged:
    * answer-draft-v1 is the core `AnswerDraft` record version, recorded under `AnswerDraftSchema`
    * in every LLM audit; the 8-claim limit is a prompt instruction (the schema bound stays
    * `AnswerDraft.MaxClaims`).
    */
  val SynthesisVersion: String = "synthesis-v4"
  val RetiredSynthesisVersions: Vector[String] =
    Vector("synthesis-v1", "synthesis-v2", "synthesis-v3")
  val AnswerDraftSchemaVersion: String = "answer-draft-v1"

  val SynthesisResource: String = s"$Root/runtime/$SynthesisVersion.md"
  val AnswerDraftSchemaResource: String = s"$Root/schemas/$AnswerDraftSchemaVersion.schema.json"

  lazy val synthesis: Either[String, VersionedText] = load(SynthesisVersion, SynthesisResource)

  lazy val answerDraftSchema: Either[String, VersionedText] =
    load(AnswerDraftSchemaVersion, AnswerDraftSchemaResource)

/** Wraps untrusted text (user questions, retrieved texts, graph strings) as data. The text is
  * written as one JSON string with `<`, `>`, and `&` escaped as `<`, `>`, `&`, so no delimiter tag
  * can be opened or closed from inside the data, and control characters are JSON escapes, so no
  * line of the data can pose as an instruction line.
  */
object DataBlock:
  /** JSON encoding of a value with the three markup characters escaped. */
  def json(v: ujson.Value): String =
    ujson.write(v).flatMap {
      case '<' => "\\u003c"
      case '>' => "\\u003e"
      case '&' => "\\u0026"
      case c   => c.toString
    }

  /** `<tag>\n<JSON string of text>\n</tag>`. The tag is a fixed lower-case name. */
  def wrap(tag: String, text: String): String =
    require(tag.matches("[a-z_]{1,40}"), "a data tag is a fixed lower-case name")
    s"<$tag>\n${json(ujson.Str(Option(text).getOrElse("")))}\n</$tag>"
