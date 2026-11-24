package scholarchain.rag.runtime.answer

import java.util.Locale
import java.util.regex.Pattern

import scala.util.Try

import scholarchain.core.ids.{IdFormats, NameKey}
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{
  AnswerClaim,
  Assertion,
  ClaimType,
  DraftClaim,
  QueryEvidence,
  QueryEvidenceBundle,
  QueryEvidenceType,
  QueryOperation,
  QueryPlan,
  ResolutionStatus,
  VerificationStatus
}
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.retrieval.SemanticContextAgent

/** Verifier settings (from configuration). `windowYears`: the configured start and end year of each
  * window, so a claim that names a window by its years is read as naming that window (H9).
  */
final case class VerifierSettings(
    windowIds: Set[String],
    allYearsWindowId: String,
    windowYears: Map[String, (Int, Int)] = Map.empty
)

/** What one query's claims are checked against: the bundle (the only evidence), the plan window,
  * the plan's topic constraint (claims that mention it must be topic claims), the plan names that
  * did not resolve (AMBIGUOUS or NOT_FOUND): no claim may name them, and the metric of the plan's
  * primary ranking ([[ClaimVerificationAgent.primaryRankMetric]]; None: the plan ranks nothing, so
  * no claim may state a rank).
  */
final case class VerificationContext(
    bundle: QueryEvidenceBundle,
    planWindowId: String,
    topicText: Option[String],
    unresolvedNames: Vector[String] = Vector.empty,
    primaryRankMetric: Option[String] = None
)

/** How a finding affects a claim's status. */
enum FindingSeverity:
  case CONFLICTING, UNSUPPORTED, PARTIAL

/** One verifier finding: a fixed code and a short detail built from field names and values. */
final case class Finding(code: String, severity: FindingSeverity, detail: String):
  def text: String = s"$code: $detail"

/** ClaimVerificationAgent (claim-verifier-v6): deterministic, no model involved. Every claim (LLM
  * drafted, or built in code) is checked against the evidence bundle:
  *
  *   1. Every cited evidence ID exists in the bundle (MISSING_EVIDENCE_ID), and the claim cites at
  *      least one item (NO_EVIDENCE). Both: UNSUPPORTED. v3 (repair 02, H7): the identity items of
  *      names that did not resolve (the AMBIGUOUS candidate lookups) are not evidence of any claim:
  *      citing one is IDENTITY_NOT_RESOLVED, and no assertion against one passes.
  *   1. Every assertion value equals the cited item's field exactly (ASSERTION_VALUE_CONFLICT:
  *      CONFLICTING; a field the item lacks: ASSERTION_FIELD_ABSENT, UNSUPPORTED). Two attribute
  *      names besides `fields` are accepted: `subjectId` (one of the item's subject IDs) and
  *      `windowId` (the item's window, when `fields` has no `windowId`).
  *   1. Identity (repair 01, H1; repair 02, H7): a claim citing an IDENTITY_RESOLUTION item whose
  *      `resolutionStatus` is not RESOLVED (IDENTITY_NOT_RESOLVED), or naming an AMBIGUOUS or
  *      NOT_FOUND plan name in any form (UNRESOLVED_NAME_IN_CLAIM: the name-key tokens of the name
  *      appear next to each other in the name key of the text in any order, a token may be its
  *      initial, so `Wang, Wei` and `W. Wang` match `Wei Wang`), is UNSUPPORTED. A claim that names
  *      a candidate of such a name and is an IDENTITY claim or uses identity-reference wording
  *      ([[ClaimVerificationAgent.IdentityReferenceWording]], for example "the researcher the
  *      question asks about") is CANDIDATE_IDENTITY_SELECTED, UNSUPPORTED. Candidates of such names
  *      reach the answer only through the deterministic candidate list; a true fact about a
  *      candidate found through a resolved researcher's own retrieval (an edge from that
  *      researcher) stays allowed when it uses neither the name nor such wording.
  *   1. Subject binding (repair 01, H2). The subject of an assertion is the subject entity of the
  *      item it cites; an assertion binds that subject when its value is one of the item's subject
  *      IDs (`subjectId`, `researcherId`, `coauthorId`, ...) or it is the item's
  *      `pathResearcherIds`. Every item a passing assertion draws on needs a bound subject
  *      (SUBJECT_NOT_ASSERTED, UNSUPPORTED) that the text names, by ID or by a resolved display
  *      name of the bundle; otherwise the value comes from another entity's record
  *      (VALUE_FROM_OTHER_SUBJECT, CONFLICTING, when the text names a bundle entity; else
  *      SUBJECT_NOT_NAMED, UNSUPPORTED). A number or ordinal after a mention of a cited entity must
  *      be a stored value of that entity's items (NUMBER_SUBJECT_MISMATCH, CONFLICTING). Every
  *      display name in the text maps to exactly one researcher (AMBIGUOUS_NAME_IN_CLAIM) that is a
  *      bound subject of the claim (NAME_NOT_ASSERTED); both UNSUPPORTED.
  *   1. Direct collaboration (H2): a COAUTHORSHIP claim, or any claim worded as direct
  *      collaboration, cites COAUTHOR_EDGE items (COAUTHOR_EDGE_MISSING), each with both endpoints
  *      named and asserted (COAUTHOR_EDGE_ENDPOINTS), and every researcher it names is an endpoint
  *      of one (COAUTHOR_EDGE_MISSING); all UNSUPPORTED. Two named researchers that are
  *      non-adjacent on a cited path and share no cited edge are a path presented as coauthorship
  *      (PATH_PRESENTED_AS_COAUTHORSHIP, CONFLICTING).
  *   1. Every identifier, window ID, and number of the claim text ([[FactTokens]], numbers in words
  *      included) is covered by a passing assertion (its value's tokens). Numbers must be covered
  *      by GRAPH evidence: a number backed only by semantic context is NUMBER_FROM_SEMANTIC_ONLY.
  *      Indefinite magnitudes (`dozens`, `hundreds`) are VAGUE_NUMBER. Uncovered: UNSUPPORTED.
  *   1. Numbers by claim shape (repair 02, H5). A claim that names more than one researcher and is
  *      neither a pair claim (COAUTHORSHIP naming exactly two) nor a PATH claim: every numeric
  *      token (digits, spelled numbers, ordinals, ranking expressions, vague magnitudes) is
  *      MULTI_SUBJECT_NUMBER, UNSUPPORTED. The one exception is a strict RANKING list (`header:
  *      <id> (<value>); <id> (<value>).`, as [[OrderingClaims]] builds it: the header names no
  *      researcher, holds no numeric token, and names the one stored property every value is
  *      asserted from on its own researcher's METRIC_RECORD in the plan window, every entry bound
  *      to its researcher's METRIC_RECORD in the plan window (H9); no rank field), where each
  *      number is tied to exactly one researcher by the grammar. A pair claim takes its numbers
  *      only from assertions on the cited COAUTHOR_EDGE of that pair (PAIR_NUMBER_NOT_FROM_PAIR); a
  *      PATH claim only from assertions on cited PATH items (PATH_NUMBER_NOT_FROM_PATH); both
  *      UNSUPPORTED. Single-researcher claims keep the subject binding above.
  *   1. Windows (repair 03, H9), one rule for every claim, pair and path claims included. The
  *      window of an assertion is the window of the item it cites. All numeric assertions (a value
  *      holding a number; identity fields excluded) of a claim come from items of one window
  *      (MIXED_WINDOW_NUMBERS). Every window the text names, by ID, by label (`all years`), or by
  *      its configured years (`2005-2014`), is that window (WINDOW_NOT_NUMBER_WINDOW). Numbers from
  *      a window other than the plan window need the text to name it (NUMBER_WINDOW_NOT_NAMED).
  *      Ranking claims (claim type RANKING, or any text with an ordinal or ranking expression) take
  *      every numeric assertion from the plan's primary window, the plan window
  *      (RANKING_WINDOW_NOT_PRIMARY), and the strict list exception below checks this per entry.
  *      All UNSUPPORTED.
  *   1. Ranks (repair 02, H6; repair 03, H11). Every ordinal and ranking expression (`top`,
  *      `first`, `ranked 2`, `number one`, `No. 1`, `#1`) states a position (a bare `top` states 1;
  *      a ranking word that states none is unchecked and UNSUPPORTED). `top N` (`in the top 3`)
  *      states a bound: it holds when the asserted rank is at most N, and its N needs no other
  *      coverage. Every other form must equal the asserted rank. In a pair claim the position must
  *      equal an asserted `coauthorRank` of that pair's edge. Otherwise the claim must name exactly
  *      one researcher, and the position must equal an asserted `rank` of that researcher's
  *      METRIC_RECORD in the plan's primary ranking (same `rankMetric` and window,
  *      [[VerificationContext]]). A `coauthorRank`, a rank of another metric or window, or another
  *      researcher's rank never supports it. Failing ordinals are UNCOVERED_ORDINAL, failing
  *      ranking expressions RANK_PHRASE_UNSUPPORTED; both UNSUPPORTED. PATH claims state no rank.
  *   1. Path hops: researcher IDs on a cited PATH item appear in its order (PATH_HOP_ORDER,
  *      CONFLICTING). A PATH claim needs a cited PATH item (PATH_EVIDENCE_MISSING, UNSUPPORTED)
  *      whose path holds every researcher ID of the text (PATH_HOP_NOT_ON_PATH, CONFLICTING) and
  *      starts and ends at its endpoints (PATH_ENDPOINTS, UNSUPPORTED).
  *   1. Topic association: a TOPIC_ASSOCIATION claim cites SEMANTIC_CONTEXT
  *      (TOPIC_WITHOUT_SEMANTIC); any other claim that mentions the plan's topic text, or cites a
  *      topic-candidate item, is TOPIC_CLAIM_MISTYPED. Both: UNSUPPORTED. Shown topic claims carry
  *      the topic uncertainty label.
  *   1. All-years community context (human decision 2): a claim citing it must name the all-years
  *      window when the plan window is another window, and must not name or cite another window
  *      (ALL_YEARS_COMMUNITY_CONTEXT_MISAPPLIED, UNSUPPORTED).
  *   1. Order: a RANKING claim lists researcher IDs in ascending order of the asserted `rank`, or,
  *      without ranks, in non-increasing order of its single asserted ordering property
  *      (ORDER_CONTRADICTS_EVIDENCE, CONFLICTING).
  *
  * Status: CONFLICTING if any CONFLICTING finding; else UNSUPPORTED if any UNSUPPORTED finding;
  * else PARTIALLY_SUPPORTED when the text holds interpretive wording the verifier cannot check
  * ([[ClaimVerificationAgent.InterpretiveWords]]), the claim is an EXPLANATION, or it makes no
  * assertion at all; else VERIFIED.
  *
  * Prompt text (v6, Phase 14 pre-flight repair, ruling R4 / finding P11-F1): checked first. A claim
  * whose text or any assertion value repeats runtime prompt text ([[PromptLeakGuard]]) is
  * PROMPT_TEXT_IN_CLAIM, UNSUPPORTED, whatever its type, evidence, or assertions. Its text is
  * replaced by [[ClaimVerificationAgent.WithheldText]], its assertions are dropped, and that
  * finding is its only finding (other findings could quote the values), so no prompt text reaches
  * the answer text, the removed claims, or explain. Its claim type and evidence IDs are kept.
  */
final class ClaimVerificationAgent(
    settings: VerifierSettings,
    promptGuard: PromptLeakGuard = PromptLeakGuard.runtime
):
  import ClaimVerificationAgent.*
  import FindingSeverity.*

  private def short(s: String): String =
    val clean = String.valueOf(s).filterNot(_.isControl)
    if clean.length <= MaxDetailChars then clean else clean.take(MaxDetailChars - 3) + "..."

  private def tokens(s: String): FactTokens = FactTokens.extract(s, settings.windowIds)

  private enum Check:
    case Ok
    case Absent
    case Conflict(actual: String)

  private def check(ev: QueryEvidence, a: Assertion): Check =
    ev.fields.get(a.field) match
      case Some(v) => if v == a.value then Check.Ok else Check.Conflict(v)
      case None    =>
        a.field match
          case "subjectId" =>
            if ev.subjectIds.contains(a.value) then Check.Ok
            else Check.Conflict(ev.subjectIds.mkString(";"))
          case "windowId" =>
            ev.graph.flatMap(_.windowId).orElse(ev.semantic.map(_.windowId)) match
              case Some(w) => if w == a.value then Check.Ok else Check.Conflict(w)
              case None    => Check.Absent
          case _ => Check.Absent

  private def decimal(s: String): Option[BigDecimal] = Try(BigDecimal(s)).toOption

  /** H5: a RANKING claim of the strict list form `header: <id> (<value>); <id> (<value>).` (the
    * form [[OrderingClaims]] builds), where the grammar ties each number to exactly one researcher:
    *   - every entry is a distinct researcher ID with a parenthesized value or `no stored value`;
    *   - every value is the exact value of one stored property, the same for all entries, asserted
    *     on that researcher's own METRIC_RECORD, and not a rank field (lists of ranks are not
    *     accepted);
    *   - the header names that property, names no researcher, and holds no numeric token;
    *   - the text holds no ordinal, vague magnitude, or ranking expression anywhere;
    *   - (H9, per entry) every value is asserted on a METRIC_RECORD of the plan's primary window,
    *     and every entry, valued or not, binds its researcher (`researcherId` or `subjectId`) on
    *     its own METRIC_RECORD of that window.
    */
  private def strictListOk(
      c: DraftClaim,
      tt: TextTokens,
      names: Vector[NameMention],
      graphOk: Vector[(Assertion, QueryEvidence)],
      primaryWindow: String
  ): Boolean =
    def ownRecord(ev: QueryEvidence, id: String): Boolean =
      ev.evidenceType == QueryEvidenceType.METRIC_RECORD && ev.subjectIds == Vector(id) &&
        windowOf(ev).contains(primaryWindow)
    val text = c.text
    val i = text.indexOf(": ")
    c.claimType == ClaimType.RANKING && i > 0 && text.endsWith(".") &&
    i + 2 < text.length - 1 && {
      val header = text.substring(0, i)
      val parsed = text
        .substring(i + 2, text.length - 1)
        .split("; ", -1)
        .toVector
        .map {
          case ListEntry(id, v) => Some(id -> v)
          case _                => None
        }
      val entries = parsed.flatten
      val ids = entries.map(_._1)
      def fieldsOf(id: String, v: String): Set[String] =
        graphOk
          .filter((a, ev) =>
            ownRecord(ev, id) && a.value == v && !IdentityFields.contains(a.field) &&
              !isRankField(a.field)
          )
          .map(_._1.field)
          .toSet
      def entryBound(id: String): Boolean =
        graphOk.exists((a, ev) =>
          ownRecord(
            ev,
            id
          ) && a.value == id && (a.field == "researcherId" || a.field == "subjectId")
        )
      val valued = entries.filter(_._2 != NoStoredValue)
      val common = valued.map(fieldsOf.tupled).reduceOption(_ intersect _).getOrElse(Set.empty)
      parsed.forall(_.isDefined) && ids.size >= 2 && ids.distinct.size == ids.size &&
      ids.forall(entryBound) &&
      ids.forall(IdFormats.isResearcherId) && common.exists(f => wordIn(header, f)) &&
      !tt.ids.exists(_.start < i) && !names.exists(_.start < i) &&
      !tt.numbers.exists(_.start < i) && tt.ordinals.isEmpty && tt.vague.isEmpty &&
      tt.ranks.isEmpty && tt.rankPhrases.isEmpty
    }

  def verify(claimId: String, c: DraftClaim, ctx: VerificationContext): AnswerClaim =
    if repeatsPrompt(c) then withheldClaim(claimId, c) else verifyAgainstEvidence(claimId, c, ctx)

  /** v6 (R4): the claim text or an assertion value repeats runtime prompt text. */
  private def repeatsPrompt(c: DraftClaim): Boolean =
    promptGuard.leaks(c.text) ||
      Option(c.assertions)
        .getOrElse(Vector.empty)
        .exists(a => a != null && promptGuard.leaks(a.value))

  /** v6 (R4): the removed form of a claim that repeats prompt text; nothing of it is quoted. */
  private def withheldClaim(claimId: String, c: DraftClaim): AnswerClaim =
    AnswerClaim(
      SchemaVersions.AnswerClaim,
      claimId,
      WithheldText,
      c.claimType,
      c.evidenceIds,
      Vector.empty,
      VerificationStatus.UNSUPPORTED,
      None,
      Vector(Finding(PromptTextFinding, UNSUPPORTED, PromptTextDetail).text)
    )

  private def verifyAgainstEvidence(
      claimId: String,
      c: DraftClaim,
      ctx: VerificationContext
  ): AnswerClaim =
    // H7: the identity items of names that did not resolve are not evidence of any claim.
    val withheld = ctx.bundle.allEvidence.filter(withheldFromSynthesis)
    val withheldIds = withheld.map(_.evidenceId).toSet
    val byId = ctx.bundle.allEvidence
      .filterNot(withheldFromSynthesis)
      .map(e => e.evidenceId -> e)
      .toMap
    val findings = Vector.newBuilder[Finding]
    def add(code: String, sev: FindingSeverity, detail: String): Unit =
      findings += Finding(code, sev, short(detail))

    if c.evidenceIds.isEmpty then add("NO_EVIDENCE", UNSUPPORTED, "the claim cites no evidence")
    c.evidenceIds
      .filterNot(id => byId.contains(id) || withheldIds.contains(id))
      .foreach(id => add("MISSING_EVIDENCE_ID", UNSUPPORTED, id))
    withheld.filter(e => c.evidenceIds.contains(e.evidenceId)).foreach { e =>
      add(
        "IDENTITY_NOT_RESOLVED",
        UNSUPPORTED,
        s"identity evidence with resolutionStatus " +
          s"${e.fields.getOrElse("resolutionStatus", "absent")} cannot support a claim"
      )
    }
    val cited = c.evidenceIds.flatMap(byId.get).distinctBy(_.evidenceId)

    val passing = Vector.newBuilder[(Assertion, QueryEvidence)]
    c.assertions.foreach { a =>
      if !c.evidenceIds.contains(a.evidenceId) then
        add("ASSERTION_EVIDENCE_NOT_CITED", UNSUPPORTED, a.evidenceId)
      else
        byId.get(a.evidenceId).foreach { ev =>
          check(ev, a) match
            case Check.Ok     => passing += (a -> ev)
            case Check.Absent =>
              add("ASSERTION_FIELD_ABSENT", UNSUPPORTED, s"${a.field} is not a field of the item")
            case Check.Conflict(actual) =>
              add(
                "ASSERTION_VALUE_CONFLICT",
                CONFLICTING,
                s"${a.field}: claimed '${short(a.value)}', evidence '${short(actual)}'"
              )
        }
    }
    val ok = passing.result()
    val (graphOk, semanticOk) = ok.partition(_._2.evidenceType.isGraph)
    // (v5, B3) Numbers come only from assertion values with no letter, so a number inside a
    // display name (`Wei Wang 0001`) or a title covers nothing; IDs and windows from all values.
    def coverage(xs: Vector[(Assertion, QueryEvidence)]): FactTokens =
      xs.foldLeft(FactTokens.empty) { (acc, x) =>
        val t = tokens(x._1.value)
        acc ++ (if x._1.value.exists(_.isLetter) then t.copy(numbers = Vector.empty)
                else t)
      }
    val gCov = coverage(graphOk)
    val sCov = coverage(semanticOk)

    // Identity (H1, H7): unresolved names are never named, in any form of their name key.
    val unresolvedKeys =
      (ctx.unresolvedNames ++ withheld.flatMap(_.fields.get("queryName")))
        .map(NameKey.normalize)
        .filter(_.nonEmpty)
        .distinct
    val textKeyTokens = NameKey.normalize(c.text).split(' ').toVector.filter(_.nonEmpty)
    unresolvedKeys
      .filter(k => nameFormIn(textKeyTokens, k.split(' ').toVector.filter(_.nonEmpty)))
      .foreach(k => add("UNRESOLVED_NAME_IN_CLAIM", UNSUPPORTED, s"the claim names '$k'"))

    // Tokens of the text. Asserted graph text values and resolved display names are protected, so
    // a stored name or title that holds a number word is not read as a number.
    val names = nameMentions(c.text, displayNames(ctx.bundle))
    val protectedSpans =
      graphOk.map(_._1.value).filter(_.exists(_.isLetter)) ++ names.map(_.text)
    val tt = FactTokens.analyze(c.text, settings.windowIds, protectedSpans, settings.windowYears)
    val textIds = tt.ids.map(_.value).distinct
    // H11: the N of `top N` is a rank bound, checked against the asserted rank (checkRanks), not a
    // stored value; every other number of the text is a fact number. (v5, B1) Only the exact form
    // `in the top N` (whitespace only between `top` and N) is a bound; any other `top N` states
    // one position, and its N is a fact number.
    def inTheTopBound(r: RankTok): Boolean =
      r.isTopBound &&
        InTheBefore.findFirstIn(c.text.substring(0, r.start)).isDefined &&
        r.valueStart.exists(v =>
          v >= r.start + 3 && c.text.substring(r.start + 3, v).forall(_.isWhitespace)
        )
    val topBoundStarts = tt.ranks.filter(inTheTopBound).flatMap(_.valueStart).toSet
    val factNumbers = tt.numbers.filterNot(n => topBoundStarts.contains(n.start))

    textIds.foreach { id =>
      if !gCov.ids.contains(id) && !sCov.ids.contains(id) then add("UNCOVERED_ID", UNSUPPORTED, id)
    }
    val textWindows = tt.windows.map(_.value).distinct
    textWindows.foreach { w =>
      if !gCov.windows.contains(w) && !sCov.windows.contains(w) then
        add("UNCOVERED_WINDOW", UNSUPPORTED, w)
    }
    factNumbers.map(_.value).distinct.foreach { n =>
      if !gCov.numbers.contains(n) then
        if sCov.numbers.contains(n) then add("NUMBER_FROM_SEMANTIC_ONLY", UNSUPPORTED, n)
        else add("UNCOVERED_NUMBER", UNSUPPORTED, n)
    }
    tt.vague.foreach(v => add("VAGUE_NUMBER", UNSUPPORTED, v.value))

    // Windows (H9): one window per claim for every numeric assertion; a window the text names is
    // that window; numbers from another window than the plan window name it; ranking claims use
    // the plan's primary window (the plan window).
    val numericAssertions =
      ok.filter((a, _) => !IdentityFields.contains(a.field) && tokens(a.value).numbers.nonEmpty)
    val numberWindows = numericAssertions.flatMap(x => windowOf(x._2)).distinct.sorted
    if numberWindows.size > 1 then
      add(
        "MIXED_WINDOW_NUMBERS",
        UNSUPPORTED,
        s"numeric assertions come from windows ${numberWindows.mkString(", ")}"
      )
    numberWindows match
      case Vector(w) =>
        textWindows.filterNot(_ == w).foreach { named =>
          add(
            "WINDOW_NOT_NUMBER_WINDOW",
            UNSUPPORTED,
            s"the text names window $named; its numbers come from window $w"
          )
        }
        if textWindows.isEmpty && w != ctx.planWindowId then
          add(
            "NUMBER_WINDOW_NOT_NAMED",
            UNSUPPORTED,
            s"numbers from window $w are presented without naming it (plan window ${ctx.planWindowId})"
          )
      case _ => ()
    val rankingClaim =
      c.claimType == ClaimType.RANKING || tt.ranks.nonEmpty || tt.ordinals.nonEmpty
    if rankingClaim then
      numberWindows.filterNot(_ == ctx.planWindowId).foreach { w =>
        add(
          "RANKING_WINDOW_NOT_PRIMARY",
          UNSUPPORTED,
          s"a ranking claim takes numbers from window $w, not the primary window ${ctx.planWindowId}"
        )
      }

    // Subject binding (H2).
    def bound(ev: QueryEvidence): Set[String] =
      ok.filter(_._2.evidenceId == ev.evidenceId)
        .flatMap { (a, e) =>
          if a.field == "pathResearcherIds" then
            a.value.split(";").toVector.filter(e.subjectIds.contains)
          else Vector(a.value).filter(e.subjectIds.contains)
        }
        .toSet
    val assertedItems = ok.map(_._2).distinctBy(_.evidenceId)
    val assertedSubjects = assertedItems.flatMap(bound).toSet
    val bundleSubjects = ctx.bundle.allEvidence.flatMap(_.subjectIds).toSet
    val named = textIds.toSet ++ names.flatMap(_.ids)
    val knownNamed = named.filter(bundleSubjects.contains)
    assertedItems.foreach { ev =>
      if bound(ev).isEmpty then
        add(
          "SUBJECT_NOT_ASSERTED",
          UNSUPPORTED,
          s"no assertion binds the subject of ${ev.evidenceId}"
        )
      if !ev.subjectIds.exists(named.contains) then
        if knownNamed.nonEmpty then
          add(
            "VALUE_FROM_OTHER_SUBJECT",
            CONFLICTING,
            s"values of ${ev.subjectIds.mkString(";")} credited to ${knownNamed.toVector.sorted.mkString(";")}"
          )
        else add("SUBJECT_NOT_NAMED", UNSUPPORTED, s"the text names no subject of ${ev.evidenceId}")
    }
    names.foreach { m =>
      if m.ids.size > 1 then
        add("AMBIGUOUS_NAME_IN_CLAIM", UNSUPPORTED, s"'${m.text}' names several researchers")
      else if !assertedSubjects.contains(m.ids.head) then
        add(
          "NAME_NOT_ASSERTED",
          UNSUPPORTED,
          s"'${m.text}' (${m.ids.head}) is not an asserted subject"
        )
    }
    // A number after a mention of a cited entity is a stored value of that entity.
    val citedSubjects = cited.flatMap(_.subjectIds).toSet
    val mentions: Vector[(Int, String)] =
      (tt.ids.filter(t => citedSubjects.contains(t.value)).map(t => t.start -> t.value) ++
        names
          .filter(_.ids.size == 1)
          .map(m => m.start -> m.ids.head)
          .filter(x => citedSubjects.contains(x._2))).sortBy(_._1)
    def subjectBefore(pos: Int): Option[String] = mentions.filter(_._1 < pos).lastOption.map(_._2)
    factNumbers.foreach { n =>
      subjectBefore(n.start).foreach { s =>
        val covered = gCov.numbers.contains(n.value)
        val bySubject = graphOk.exists((a, ev) =>
          ev.subjectIds.contains(s) && tokens(a.value).numbers.contains(n.value)
        )
        if covered && !bySubject then
          add("NUMBER_SUBJECT_MISMATCH", CONFLICTING, s"${n.value} is not a stored value of $s")
      }
    }

    val lower = c.text.toLowerCase(Locale.ROOT)
    val namedResearchers =
      (textIds ++ names.flatMap(_.ids.toVector.sorted)).filter(IdFormats.isResearcherId).distinct

    // H7: naming a candidate of an unresolved name as its identity (IDENTITY claim type, or
    // identity-reference wording) selects an identity the name index did not resolve.
    val candidateIds = withheld.flatMap(_.subjectIds).toSet
    val namedCandidates = namedResearchers.filter(candidateIds.contains)
    if namedCandidates.nonEmpty &&
      (c.claimType == ClaimType.IDENTITY || IdentityReferenceWording.findFirstIn(lower).isDefined)
    then
      add(
        "CANDIDATE_IDENTITY_SELECTED",
        UNSUPPORTED,
        s"${namedCandidates.mkString(";")} is a candidate of a name that did not resolve"
      )

    // Numbers by claim shape (H5) and ranks (H6).
    def canonical(a: Assertion): String = FactTokens.canonicalNumber(a.value)
    def isPrimary(ev: QueryEvidence): Boolean =
      ev.evidenceType == QueryEvidenceType.METRIC_RECORD &&
        ctx.primaryRankMetric.exists(m => ev.fields.get("rankMetric").contains(m)) &&
        ev.graph.flatMap(_.windowId).contains(ctx.planWindowId)
    def checkRanks(allowed: Set[String], source: String): Unit =
      tt.ordinals.map(_.value).distinct.filterNot(allowed.contains).foreach { n =>
        add("UNCOVERED_ORDINAL", UNSUPPORTED, s"ordinal $n is not an asserted $source")
      }
      val allowedDecimals = allowed.flatMap(decimal)
      tt.ranks.foreach { r =>
        // H11: `top N` holds for any asserted rank from 1 to N; every other form is exact.
        val holds =
          if inTheTopBound(r) then
            r.value
              .flatMap(decimal)
              .exists(n => allowedDecimals.exists(a => a >= BigDecimal(1) && a <= n))
          else r.position.exists(allowed.contains)
        if !holds then
          add(
            "RANK_PHRASE_UNSUPPORTED",
            UNSUPPORTED,
            s"'${r.word}' (position ${r.position.getOrElse("none")}) is not an asserted $source"
          )
      }
    val numericTokens: Vector[String] =
      (tt.numbers.map(t => t.start -> t.value) ++
        tt.ordinals.map(t => t.start -> s"ordinal ${t.value}") ++
        tt.vague.map(t => t.start -> t.value) ++
        tt.ranks.map(t => t.start -> t.word)).sortBy(_._1).map(_._2).distinct
    val pairClaim = c.claimType == ClaimType.COAUTHORSHIP && namedResearchers.size == 2
    val pathClaim = c.claimType == ClaimType.PATH
    if namedResearchers.size > 1 && !pairClaim && !pathClaim then
      if !strictListOk(c, tt, names, graphOk, ctx.planWindowId) then
        numericTokens.foreach { v =>
          add(
            "MULTI_SUBJECT_NUMBER",
            UNSUPPORTED,
            s"'$v' in a claim naming ${namedResearchers.size} researchers cannot be tied to one"
          )
        }
    else if pairClaim then
      val pair = namedResearchers.toSet
      val pairOk = graphOk.filter((_, ev) =>
        ev.evidenceType == QueryEvidenceType.COAUTHOR_EDGE && ev.subjectIds.toSet == pair
      )
      val pairNumbers = coverage(pairOk).numbers.toSet
      factNumbers.map(_.value).distinct.filterNot(pairNumbers.contains).foreach { n =>
        add("PAIR_NUMBER_NOT_FROM_PAIR", UNSUPPORTED, s"$n is not asserted from the pair's edge")
      }
      checkRanks(
        pairOk.filter(_._1.field == "coauthorRank").map(x => canonical(x._1)).toSet,
        "coauthorRank of the pair's edge"
      )
    else if pathClaim then
      val pathNumbers =
        coverage(graphOk.filter(_._2.evidenceType == QueryEvidenceType.PATH)).numbers.toSet
      factNumbers.map(_.value).distinct.filterNot(pathNumbers.contains).foreach { n =>
        add("PATH_NUMBER_NOT_FROM_PATH", UNSUPPORTED, s"$n is not asserted from a cited path")
      }
      checkRanks(Set.empty, "rank (a path has none)")
    else
      val primaryRanks = namedResearchers match
        case Vector(r) =>
          graphOk
            .filter((a, ev) => a.field == "rank" && isPrimary(ev) && ev.subjectIds == Vector(r))
            .map(x => canonical(x._1))
            .toSet
        case _ => Set.empty[String]
      checkRanks(primaryRanks, "rank of the named researcher in the primary ranking")

    // Path hops.
    val textResearchers = textIds.filter(IdFormats.isResearcherId)
    val paths = cited.filter(_.evidenceType == QueryEvidenceType.PATH)
    def inOrder(path: Vector[String], ids: Vector[String]): Boolean =
      val idx = ids.map(path.indexOf)
      idx.zip(idx.drop(1)).forall((a, b) => a < b)
    paths.foreach { p =>
      val on = textResearchers.filter(p.subjectIds.contains)
      if !inOrder(p.subjectIds, on) then
        add("PATH_HOP_ORDER", CONFLICTING, "researcher IDs are not in the order of the cited path")
    }
    if c.claimType == ClaimType.PATH then
      if paths.isEmpty then add("PATH_EVIDENCE_MISSING", UNSUPPORTED, "a PATH claim cites no path")
      else
        val offPath = textResearchers.filterNot(r => paths.exists(_.subjectIds.contains(r)))
        offPath.foreach(r => add("PATH_HOP_NOT_ON_PATH", CONFLICTING, r))
        val complete = paths.exists(p =>
          textResearchers.nonEmpty && textResearchers.forall(p.subjectIds.contains) &&
            inOrder(p.subjectIds, textResearchers) &&
            textResearchers.head == p.subjectIds.head && textResearchers.last == p.subjectIds.last
        )
        if offPath.isEmpty && !complete then
          add("PATH_ENDPOINTS", UNSUPPORTED, "the text does not run from the path's first to last")

    // Direct collaboration (H2): claim types bind evidence types.
    val strong = StrongDirectWording.findFirstIn(lower).isDefined
    val weak = WeakDirectWording.findFirstIn(lower).isDefined
    val direct = c.claimType == ClaimType.COAUTHORSHIP || strong ||
      (weak && c.claimType != ClaimType.PATH)
    if direct then
      val edges = cited.filter(_.evidenceType == QueryEvidenceType.COAUTHOR_EDGE)
      if edges.isEmpty then
        add("COAUTHOR_EDGE_MISSING", UNSUPPORTED, "a direct-collaboration claim cites no edge")
      edges.foreach { e =>
        val b = bound(e)
        if !e.subjectIds.forall(b.contains) || !e.subjectIds.forall(named.contains) then
          add(
            "COAUTHOR_EDGE_ENDPOINTS",
            UNSUPPORTED,
            s"both endpoints of ${e.evidenceId} must be named and asserted"
          )
      }
      if edges.nonEmpty then
        namedResearchers
          .filterNot(r => edges.exists(_.subjectIds.contains(r)))
          .foreach(r => add("COAUTHOR_EDGE_MISSING", UNSUPPORTED, s"$r is on no cited edge"))
      for
        x <- namedResearchers
        y <- namedResearchers
        if x < y
        if !edges.exists(e => e.subjectIds.toSet == Set(x, y))
        if paths.exists(p =>
          p.subjectIds.contains(x) && p.subjectIds.contains(y) &&
            math.abs(p.subjectIds.indexOf(x) - p.subjectIds.indexOf(y)) > 1
        )
      do
        add(
          "PATH_PRESENTED_AS_COAUTHORSHIP",
          CONFLICTING,
          s"$x and $y are joined by a path, not a coauthor edge"
        )

    // Topic association.
    val semanticCited = cited.filter(_.evidenceType == QueryEvidenceType.SEMANTIC_CONTEXT)
    val topicCandidateCited =
      semanticCited.exists(_.fields.get("retrievalMode").contains(SemanticContextAgent.TopicMode))
    val mentionsTopic =
      ctx.topicText.exists(t => t.trim.nonEmpty && lower.contains(t.trim.toLowerCase(Locale.ROOT)))
    if c.claimType == ClaimType.TOPIC_ASSOCIATION then
      if semanticCited.isEmpty then
        add("TOPIC_WITHOUT_SEMANTIC", UNSUPPORTED, "a topic association cites no semantic context")
    else if mentionsTopic || topicCandidateCited then
      add("TOPIC_CLAIM_MISTYPED", UNSUPPORTED, "a topic association must be a TOPIC_ASSOCIATION")

    // All-years community context (human decision 2 before step 3b).
    val allYears = settings.allYearsWindowId
    val allYearsCommunity = semanticCited.exists(e =>
      e.fields.get("contextLabel").contains(SemanticContextAgent.AllYearsCommunityLabel) ||
        (e.fields
          .get("documentType")
          .contains(VectorDocumentType.COLLABORATION_COMMUNITY.wireName) &&
          e.semantic.exists(_.windowId == allYears))
    )
    if allYearsCommunity then
      val textWindows = tt.windows.map(_.value)
      val otherInText = textWindows.filter(_ != allYears)
      val otherCited = cited.flatMap(_.graph.flatMap(_.windowId)).filter(_ != allYears)
      val unlabelled = ctx.planWindowId != allYears && !textWindows.contains(allYears)
      if otherInText.nonEmpty || otherCited.nonEmpty || unlabelled then
        add(
          "ALL_YEARS_COMMUNITY_CONTEXT_MISAPPLIED",
          UNSUPPORTED,
          s"all-years community context presented for window ${ctx.planWindowId}"
        )

    // Ranking order.
    if c.claimType == ClaimType.RANKING then
      val metricOk = ok.filter((a, ev) =>
        ev.evidenceType == QueryEvidenceType.METRIC_RECORD && !IdentityFields.contains(a.field)
      )
      val byField = metricOk
        .groupBy(_._1.field)
        .filter((_, xs) => xs.map(_._2.evidenceId).distinct.size >= 2)
      val chosen =
        if byField.contains("rank") then Some("rank")
        else if byField.size == 1 then Some(byField.keys.head)
        else None
      chosen.foreach { p =>
        val seq = textResearchers.flatMap(r =>
          byField(p).find(_._2.subjectIds.headOption.contains(r)).flatMap(x => decimal(x._1.value))
        )
        val pairs = seq.zip(seq.drop(1))
        val ordered =
          if p == "rank" then pairs.forall((a, b) => a < b) else pairs.forall((a, b) => a >= b)
        if !ordered then
          add("ORDER_CONTRADICTS_EVIDENCE", CONFLICTING, s"researchers are not ordered by $p")
      }

    // Interpretive wording the verifier cannot check.
    val interpretive = InterpretiveWords.findFirstIn(lower)
    interpretive.foreach(w => add("INTERPRETIVE_TEXT_UNCHECKED", PARTIAL, w))
    if c.claimType == ClaimType.EXPLANATION then
      add("INTERPRETIVE_TEXT_UNCHECKED", PARTIAL, "explanation")
    if c.assertions.isEmpty then add("NO_ASSERTION", PARTIAL, "the text makes no checked assertion")

    val all = findings.result().distinct
    val status =
      if all.exists(_.severity == CONFLICTING) then VerificationStatus.CONFLICTING
      else if all.exists(_.severity == UNSUPPORTED) then VerificationStatus.UNSUPPORTED
      else if all.exists(_.severity == PARTIAL) then VerificationStatus.PARTIALLY_SUPPORTED
      else VerificationStatus.VERIFIED
    val topic = c.claimType == ClaimType.TOPIC_ASSOCIATION
    val label = status match
      case VerificationStatus.PARTIALLY_SUPPORTED =>
        Some(if topic then s"${SemanticContextAgent.TopicLabel}; $PartialLabel" else PartialLabel)
      case VerificationStatus.VERIFIED if topic => Some(SemanticContextAgent.TopicLabel)
      case _                                    => None
    AnswerClaim(
      SchemaVersions.AnswerClaim,
      claimId,
      c.text,
      c.claimType,
      c.evidenceIds,
      c.assertions,
      status,
      label,
      all.take(MaxFindings).map(_.text)
    )

/** A display name found in a claim text, and the researchers it names in the bundle. */
final case class NameMention(text: String, start: Int, ids: Set[String])

object ClaimVerificationAgent:
  val Version: String = "claim-verifier-v6"

  /** v6 (R4): the finding of a claim that repeats runtime prompt text, and its fixed detail. */
  val PromptTextFinding: String = "PROMPT_TEXT_IN_CLAIM"
  val PromptTextDetail: String =
    "the claim repeats runtime prompt text; its text and assertions are withheld"

  /** v6 (R4): the text shown for a claim that repeats runtime prompt text. */
  val WithheldText: String = "[claim withheld by ScholarChain: it repeated runtime prompt text]"

  /** v5 (B1): the text right before a `top N` that is a rank bound (`... in the top 3`). */
  private[answer] val InTheBefore: scala.util.matching.Regex = """(?i)\bin\s+the\s+$""".r

  /** The window of an item: its graph window, else the window its semantic context describes. */
  def windowOf(ev: QueryEvidence): Option[String] =
    ev.graph.flatMap(_.windowId).orElse(ev.semantic.map(_.windowId))

  /** One entry of a strict RANKING list: a researcher ID, a space, and a parenthesized value. */
  private[answer] val ListEntry: scala.util.matching.Regex = """(\S+) \(([^()]*)\)""".r

  /** The entry value [[OrderingClaims]] writes for a researcher without a stored value. */
  val NoStoredValue: String = "no stored value"

  /** True when `word` occurs in `text` as a whole word (not glued to letters, digits, or `_`). */
  def wordIn(text: String, word: String): Boolean =
    word.nonEmpty &&
      ("(?<![\\p{L}\\p{N}_])" + Pattern.quote(word) + "(?![\\p{L}\\p{N}_])").r
        .findFirstIn(text)
        .isDefined

  /** H7: true when the name-key tokens `key` of an unresolved name occur in `text` (the name-key
    * tokens of a claim text) as one run of adjacent tokens in any order, where a text token may be
    * the initial of a key token (at least one token in full): `wang wei`, `w wang`, and `wei wang
    * 0001` all hold `wei wang`. A one-token key needs that token in full.
    */
  def nameFormIn(text: Vector[String], key: Vector[String]): Boolean =
    val n = key.size
    def fits(window: Vector[String], order: Vector[String]): Boolean =
      window.zip(order).forall((t, k) => t == k || (n > 1 && t.length == 1 && k.startsWith(t))) &&
        window.zip(order).exists((t, k) => t == k)
    val orders =
      if n <= MaxPermutedNameTokens then key.permutations.toVector else Vector(key.sorted)
    n > 0 && text.sliding(n).exists { w =>
      w.size == n && (if n <= MaxPermutedNameTokens then orders.exists(fits(w, _))
                      else w.sorted == key.sorted)
    }

  /** Name keys with more tokens than this are matched as an exact token multiset (no initials). */
  val MaxPermutedNameTokens: Int = 6

  /** H7: wording that presents a researcher as the identity of a queried name. A claim that names a
    * candidate of an unresolved name and uses one of these words is CANDIDATE_IDENTITY_SELECTED.
    */
  val IdentityReferenceWording: scala.util.matching.Regex =
    ("\\b(question|questions|ask|asks|asked|asking|query|queries|queried|request|requested|" +
      "named|name|refers?|referred|referring|meant|means|intended|identity|identical|identified|" +
      "identifies|ambiguous|candidates?|same\\s+(person|researcher|individual|author)|" +
      "the\\s+one)\\b").r

  /** The metric of a plan's primary ranking, as the `rankMetric` value of its METRIC_RECORDs:
    * RANK_RESEARCHERS ranks by `metric`; otherwise BRIDGE_RANKING by `metric` or the participation
    * coefficient; otherwise MAX_TEAM_SIZE without named researchers by M_r. None: the plan ranks
    * nothing in its window, so no claim may state a rank (TEMPORAL_COMPARISON ranks other windows).
    */
  def primaryRankMetric(plan: QueryPlan): Option[String] =
    val ops = plan.operations
    if ops.contains(QueryOperation.RANK_RESEARCHERS) then plan.metric.map(_.toString)
    else if ops.contains(QueryOperation.BRIDGE_RANKING) then
      Some(plan.metric.getOrElse(CollaborationMetric.PARTICIPATION_COEFFICIENT).toString)
    else if ops.contains(QueryOperation.MAX_TEAM_SIZE) && plan.researcherCount == 0 then
      Some(CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER.toString)
    else None

  val PartialLabel: String =
    "partially supported: wording beyond the checked values is not verified against the evidence"

  val MaxDetailChars: Int = 120
  val MaxFindings: Int = 20

  /** Assertion fields that identify an item rather than order it. */
  val IdentityFields: Set[String] = Set(
    "researcherId",
    "subjectId",
    "windowId",
    "displayName",
    "rankMetric",
    "rankProperty",
    "coauthorId"
  )

  /** Fields that hold a position in an ordering (the ordering evidence of ordinals and ranks). */
  def isRankField(field: String): Boolean =
    field == "rank" || field == "position" || field.toLowerCase(Locale.ROOT).endsWith("rank")

  /** IDENTITY_RESOLUTION items whose status is not RESOLVED (an AMBIGUOUS name's candidates): never
    * shown to synthesis and never support a claim.
    */
  def withheldFromSynthesis(e: QueryEvidence): Boolean =
    e.evidenceType == QueryEvidenceType.IDENTITY_RESOLUTION &&
      !e.fields.get("resolutionStatus").contains(ResolutionStatus.RESOLVED.toString)

  private def usableName(n: String): Boolean =
    n != null && n.trim.length >= 3 && n.exists(_.isLetter) && !n.contains(':') &&
      !n.exists(_.isControl)

  /** Resolved display names of the bundle (lower case) and the researcher each one names: the
    * `displayName` of METRIC_RECORD items and of RESOLVED identity items (with their `queryName`),
    * the `coauthorDisplayName` of COAUTHOR_EDGE items, and the `nameN` hops of PATH items. Withheld
    * identity items contribute nothing.
    */
  def displayNames(b: QueryEvidenceBundle): Map[String, Set[String]] =
    b.graphEvidence
      .flatMap { e =>
        e.evidenceType match
          case QueryEvidenceType.METRIC_RECORD =>
            e.fields.get("displayName").map(_ -> e.subjectIds.head).toVector
          case QueryEvidenceType.IDENTITY_RESOLUTION
              if !withheldFromSynthesis(e) && e.subjectIds.size == 1 =>
            Vector("displayName", "queryName").flatMap(f =>
              e.fields.get(f).map(_ -> e.subjectIds.head)
            )
          case QueryEvidenceType.COAUTHOR_EDGE =>
            (for
              n <- e.fields.get("coauthorDisplayName")
              id <- e.fields.get("coauthorId")
            yield n -> id).toVector
          case QueryEvidenceType.PATH =>
            e.subjectIds.zipWithIndex.flatMap((id, i) => e.fields.get(s"name$i").map(_ -> id))
          case _ => Vector.empty
      }
      .filter((n, _) => usableName(n))
      .groupMap(_._1.trim.toLowerCase(Locale.ROOT))(_._2)
      .view
      .mapValues(_.toSet)
      .toMap

  /** Display names of `names` found in `text` (case-insensitive, whole words, longest first; a
    * found name is masked so a shorter name inside it is not found again), in text order.
    */
  def nameMentions(text: String, names: Map[String, Set[String]]): Vector[NameMention] =
    var t = Option(text).getOrElse("")
    val found = Vector.newBuilder[NameMention]
    names.keys.toVector.sortBy(n => (-n.length, n)).foreach { n =>
      val p = ("(?iu)(?<![\\p{L}\\p{N}_])" + Pattern.quote(n) + "(?![\\p{L}\\p{N}_])").r
      p.findAllMatchIn(t).toVector.reverse.foreach { m =>
        found += NameMention(m.matched, m.start, names(n))
        t = t.substring(0, m.start) + (" " * (m.end - m.start)) + t.substring(m.end)
      }
    }
    found.result().sortBy(_.start)

  /** Direct-collaboration wording that applies to every claim type. */
  val StrongDirectWording: scala.util.matching.Regex =
    ("\\b(direct(ly)?\\s+(co-?authors?|co-?authored|co-?authorship|collaborat\\w*)|" +
      "directly\\s+(worked|published))\\b").r

  /** Direct-collaboration wording that applies to every claim type but PATH (a path text may say
    * that consecutive hops coauthored).
    */
  val WeakDirectWording: scala.util.matching.Regex =
    ("\\b((are|were|is|was)\\s+(both\\s+)?co-?authors?|co-?authored\\s+(\\w+\\s+){0,2}with|" +
      "co-?authors?\\s+of|collaborated\\s+with|worked\\s+with|published\\s+(\\w+\\s+){0,2}with)\\b").r

  /** Comparative, superlative, causal, and evaluative words: the verifier cannot check them against
    * stored values, so a claim using one is at most PARTIALLY_SUPPORTED (shown with a label).
    */
  val InterpretiveWords: scala.util.matching.Regex =
    ("\\b(more|less|fewer|higher|lower|larger|smaller|greater|bigger|highest|lowest|largest|" +
      "smallest|greatest|biggest|most|least|best|worst|because|therefore|thus|hence|suggests?|" +
      "indicates?|implies|likely|probably|important|influential|central|prominent|stronger|" +
      "strongest|strong|weaker|weak|broader|broad|narrow|intense|significant|significantly|" +
      "notable|notably|leading|key|dominant|prolific)\\b").r
