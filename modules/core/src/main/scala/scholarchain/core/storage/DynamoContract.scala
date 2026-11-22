package scholarchain.core.storage

import java.nio.charset.StandardCharsets
import java.time.Instant

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.Wire

/** A DynamoDB attribute value, independent of any AWS SDK (core has no AWS dependency). */
enum AttributeValue:
  case S(value: String)
  case N(value: String)
  case BOOL(value: Boolean)
  case L(values: Vector[AttributeValue])

/** How an item is written. IF_NOT_EXISTS: the put carries the condition that no item with the same
  * primary key exists (`attribute_not_exists(<partition key>)`); a loader that meets an existing
  * item treats an identical one as already written and a different one as a conflict.
  */
enum PutCondition:
  case IF_NOT_EXISTS, UNCONDITIONAL

/** The five DynamoDB tables (dynamodb-items-v1). Table names in AWS come from configuration
  * (`scholarchain.storage.dynamodb.tables.*`); `logicalName` names the table in contracts and load
  * files. Every key attribute is a string (S). No table has a secondary index.
  */
enum DynamoTable(
    val logicalName: String,
    val partitionKey: String,
    val sortKey: String,
    val ttlAttribute: Option[String],
    val accessPatterns: Vector[String]
):
  case RUN_LEDGER
      extends DynamoTable(
        "RunLedger",
        "runId",
        "entryKey",
        None,
        Vector(
          "GetItem(runId, entryKey = \"manifest\"): the manifest row of one run",
          "Query(runId): every ledger row of one run, in entryKey order",
          "Query(runId, begins_with(entryKey, \"step#\")): the steps of one run in step order " +
            "(zero-padded step numbers sort numerically)",
          "GetItem(runId, entryKey = \"load#<store>\"): the load record of one store for one run"
        )
      )
  case ENTITY_LINK_CACHE
      extends DynamoTable(
        "EntityLinkCache",
        "mentionId",
        "researcherId",
        None,
        Vector(
          "Query(mentionId): the researcher(s) one author mention resolves to, with merge " +
            "status, resolution status, confidence, and decision counts (identity uncertainty)",
          "GetItem(mentionId, researcherId): whether one mention resolves to one researcher"
        )
      )
  case QUERY_SESSION
      extends DynamoTable(
        "QuerySession",
        "queryId",
        "sessionKey",
        Some("expiresAt"),
        Vector("GetItem(queryId, sessionKey = \"session\"): the state of one query session")
      )
  case EVIDENCE_BUNDLE
      extends DynamoTable(
        "EvidenceBundle",
        "queryId",
        "evidenceId",
        None,
        Vector(
          "Query(queryId): every evidence item of one query's bundle (audit)",
          "GetItem(queryId, evidenceId): one cited evidence item"
        )
      )
  case ARTIFACT_REGISTRY
      extends DynamoTable(
        "ArtifactRegistry",
        "artifactKind",
        "artifactId",
        None,
        Vector(
          "GetItem(artifactKind, artifactId): the S3 URI, SHA-256, schema version, and graph run " +
            "of one artifact",
          "Query(artifactKind, begins_with(artifactId, \"run=<hex>/\")): every artifact of one " +
            "kind from one graph run"
        )
      )

/** Shared DynamoDB contract values and the DynamoDB JSON line format.
  *
  * Service limits (AWS documentation, checked 2026-11-17; re-verify in the AWS window):
  * BatchWriteItem takes at most 25 put or delete requests; a partition key value is at most 2,048
  * bytes and a sort key value at most 1,024 bytes; an item is at most 400 KB.
  *
  * Every item carries `contractVersion` = `dynamodb-items-v1`. Item size is estimated as the sum of
  * the UTF-8 lengths of attribute names and values (an upper bound of DynamoDB's own count).
  *
  * Line format of JSONL load files (for example `dynamodb/EntityLinkCache.jsonl`): one item per
  * line as `{"Item":{<name>:<DynamoDB JSON value>,...}}`, attribute names in ascending order,
  * values as `{"S":"..."}`, `{"N":"..."}`, `{"BOOL":true}`, or `{"L":[...]}`. This is the DynamoDB
  * JSON format that BatchWriteItem and DynamoDB import from S3 both read.
  */
object DynamoContract:
  val Version: String = StorageContractVersions.DynamoDbItems
  val ContractVersionAttribute: String = "contractVersion"
  val MaxBatchWriteItems: Int = 25
  val MaxPartitionKeyBytes: Int = 2048
  val MaxSortKeyBytes: Int = 1024
  val MaxItemBytes: Int = 400 * 1024

  /** Largest JSON text kept in one string attribute (ledger details, query plans). */
  val MaxJsonAttributeBytes: Int = 64 * 1024

  /** Largest wire-encoded EvidenceItem kept in one EvidenceBundle item. */
  val MaxEvidenceItemJsonBytes: Int = 350 * 1024

  def utf8Length(s: String): Int = s.getBytes(StandardCharsets.UTF_8).length

  def estimatedSize(item: Map[String, AttributeValue]): Long =
    def size(v: AttributeValue): Long = v match
      case AttributeValue.S(s)    => utf8Length(s).toLong
      case AttributeValue.N(n)    => n.length.toLong
      case AttributeValue.BOOL(_) => 1L
      case AttributeValue.L(xs)   => 3L + xs.map(x => 1L + size(x)).sum
    item.map((k, v) => utf8Length(k).toLong + size(v)).sum

  /** Key-size and item-size checks shared by every item type. */
  def checkLimits(table: DynamoTable, item: Map[String, AttributeValue]): Vector[ValidationError] =
    def keyBytes(name: String): Int = item.get(name) match
      case Some(AttributeValue.S(s)) => utf8Length(s)
      case _                         => 0
    Vector(
      Option.when(keyBytes(table.partitionKey) > MaxPartitionKeyBytes)(
        InvalidField(table.partitionKey, s"must be at most $MaxPartitionKeyBytes bytes")
      ),
      Option.when(keyBytes(table.sortKey) > MaxSortKeyBytes)(
        InvalidField(table.sortKey, s"must be at most $MaxSortKeyBytes bytes")
      ),
      Option.when(estimatedSize(item) > MaxItemBytes)(
        InvalidField(table.logicalName, s"item must be at most $MaxItemBytes bytes")
      )
    ).flatten

  // ---- DynamoDB JSON ----------------------------------------------------------------------------

  def toJson(v: AttributeValue): ujson.Value = v match
    case AttributeValue.S(s)    => ujson.Obj("S" -> ujson.Str(s))
    case AttributeValue.N(n)    => ujson.Obj("N" -> ujson.Str(n))
    case AttributeValue.BOOL(b) => ujson.Obj("BOOL" -> ujson.Bool(b))
    case AttributeValue.L(xs)   => ujson.Obj("L" -> ujson.Arr(xs.map(toJson)*))

  private val NumberForm = "-?(0|[1-9][0-9]*)(\\.[0-9]+)?".r

  def fromJson(v: ujson.Value): Either[String, AttributeValue] = v match
    case ujson.Obj(m) if m.size == 1 =>
      m.head match
        case ("S", ujson.Str(s))                          => Right(AttributeValue.S(s))
        case ("N", ujson.Str(n)) if NumberForm.matches(n) => Right(AttributeValue.N(n))
        case ("BOOL", ujson.Bool(b))                      => Right(AttributeValue.BOOL(b))
        case ("L", ujson.Arr(xs))                         =>
          xs.foldLeft[Either[String, Vector[AttributeValue]]](Right(Vector.empty)) { (acc, x) =>
            for a <- acc; y <- fromJson(x) yield a :+ y
          }.map(AttributeValue.L(_))
        case (t, _) => Left(s"unsupported or malformed DynamoDB JSON value of type '$t'")
    case _ => Left("a DynamoDB JSON value is an object with exactly one type key")

  /** One JSONL line: `{"Item":{...}}` with attribute names sorted (no line terminator). */
  def itemLine(item: Map[String, AttributeValue]): String =
    val attrs = ujson.Obj.from(item.toVector.sortBy(_._1).map((k, v) => k -> toJson(v)))
    ujson.write(ujson.Obj("Item" -> attrs))

  def parseItemLine(line: String): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    def fail(reason: String) = Left(Vector(MalformedJson("DynamoItem", reason)))
    val parsed =
      try Right(ujson.read(line))
      catch case NonFatal(e) => Left(String.valueOf(e.getMessage))
    parsed match
      case Left(msg)                                          => fail(msg)
      case Right(ujson.Obj(top)) if top.keySet == Set("Item") =>
        top("Item") match
          case ujson.Obj(attrs) =>
            attrs.toVector.foldLeft[Either[String, Map[String, AttributeValue]]](Right(Map.empty)) {
              case (acc, (k, v)) => for a <- acc; x <- fromJson(v) yield a + (k -> x)
            } match
              case Left(e)  => fail(e)
              case Right(m) => Right(m)
          case _ => fail("\"Item\" must be an object")
      case Right(_) => fail("a line must be an object with the single key \"Item\"")

  def num(l: Long): AttributeValue = AttributeValue.N(l.toString)
  def num(d: Double): AttributeValue =
    AttributeValue.N(java.math.BigDecimal.valueOf(d).toPlainString)

/** Typed reads from an item, collecting every error. */
private[storage] final class ItemReader(item: Map[String, AttributeValue]):
  private val errors = Vector.newBuilder[ValidationError]
  def result: Vector[ValidationError] = errors.result()
  def add(e: ValidationError): Unit = errors += e

  private def get(name: String): Option[AttributeValue] = Option(item).flatMap(_.get(name))

  def str(name: String): String = get(name) match
    case Some(AttributeValue.S(s)) => s
    case Some(_)                   => add(InvalidField(name, "must be a string (S)")); null
    case None                      => add(BlankField(name)); null

  def optStr(name: String): Option[String] = get(name) match
    case Some(AttributeValue.S(s)) => Some(s)
    case Some(_)                   => add(InvalidField(name, "must be a string (S)")); None
    case None                      => None

  private def number[A](name: String, parse: String => Option[A], what: String): Option[A] =
    get(name) match
      case Some(AttributeValue.N(n)) =>
        val v = parse(n)
        if v.isEmpty then add(InvalidField(name, s"must be $what"))
        v
      case Some(_) => add(InvalidField(name, "must be a number (N)")); None
      case None    => None

  def long(name: String): Long =
    if get(name).isEmpty then add(BlankField(name))
    number(name, _.toLongOption, "a whole number").getOrElse(0L)

  def optLong(name: String): Option[Long] = number(name, _.toLongOption, "a whole number")

  def int(name: String): Int =
    if get(name).isEmpty then add(BlankField(name))
    number(name, _.toIntOption, "a 32-bit whole number").getOrElse(0)

  def dbl(name: String): Double =
    if get(name).isEmpty then add(BlankField(name))
    number(name, s => s.toDoubleOption.filter(d => !d.isNaN && !d.isInfinite), "a finite number")
      .getOrElse(Double.NaN)

  def strList(name: String): Vector[String] = get(name) match
    case Some(AttributeValue.L(xs)) =>
      xs.flatMap {
        case AttributeValue.S(s) => Some(s)
        case _                   => add(InvalidField(name, "must be a list of strings")); None
      }
    case Some(_) => add(InvalidField(name, "must be a list (L)")); Vector.empty
    case None    => add(BlankField(name)); Vector.empty

  def enumOf[E](name: String, values: Array[E]): Option[E] =
    Option(str(name)).flatMap { s =>
      val found = values.find(_.toString == s)
      if found.isEmpty then add(InvalidField(name, "is not a known value"))
      found
    }

  def bool(name: String): Boolean = get(name) match
    case Some(AttributeValue.BOOL(b)) => b
    case Some(_)                      => add(InvalidField(name, "must be a boolean (BOOL)")); false
    case None                         => add(BlankField(name)); false

  def absent(name: String, reason: String): Unit =
    if get(name).isDefined then add(InvalidField(name, reason))

  def contractVersion(): Unit = contractVersionIs(DynamoContract.Version)

  def contractVersionIs(expected: String): Unit =
    val v = str(DynamoContract.ContractVersionAttribute)
    if v != null && v != expected then add(UnsupportedSchemaVersion("DynamoItem", v, Set(expected)))

private[storage] object ItemChecks:
  def instant(field: String, s: String): Vector[ValidationError] =
    if s != null && Try(Instant.parse(s)).isSuccess then Vector.empty
    else Vector(InvalidField(field, "must be an ISO-8601 instant"))

  def jsonObject(field: String, s: String, maxBytes: Int): Vector[ValidationError] =
    if s == null then Vector(BlankField(field))
    else if DynamoContract.utf8Length(s) > maxBytes then
      Vector(InvalidField(field, s"must be at most $maxBytes bytes"))
    else
      val ok =
        try ujson.read(s).isInstanceOf[ujson.Obj]
        catch case NonFatal(_) => false
      if ok then Vector.empty else Vector(InvalidField(field, "must be a JSON object"))

  def id(field: String, s: String, expected: String)(
      ok: String => Boolean
  ): Vector[ValidationError] =
    if s != null && ok(s) then Vector.empty
    else Vector(MalformedStableId(field, String.valueOf(s), expected))

  def finish[A](
      table: DynamoTable,
      value: A,
      item: Map[String, AttributeValue],
      errors: Vector[ValidationError]
  ): Either[Vector[ValidationError], A] =
    val all = errors ++ DynamoContract.checkLimits(table, item)
    if all.isEmpty then Right(value) else Left(all)

import DynamoContract.num
import ItemChecks.*

// ---- RunLedger ---------------------------------------------------------------------------------

/** RunLedger sort key: `manifest`, `step#NNN` (three digits, 000-999), or `load#<store>` (store in
  * lower case: neptune, dynamodb, s3_vectors, s3).
  */
enum LedgerEntryKey:
  case Manifest
  case Step(number: Int)
  case Load(target: LoadTarget)

  def render: String = this match
    case Manifest => "manifest"
    case Step(n)  => f"step#$n%03d"
    case Load(t)  => s"load#${t.toString.toLowerCase(java.util.Locale.ROOT)}"

object LedgerEntryKey:
  val MaxStep: Int = 999
  private val StepForm = "step#([0-9]{3})".r
  private val LoadForm = "load#([a-z_0-9]+)".r

  def parse(s: String): Either[ValidationError, LedgerEntryKey] = s match
    case "manifest"  => Right(Manifest)
    case StepForm(n) => Right(Step(n.toInt))
    case LoadForm(t) =>
      LoadTarget.values
        .find(_.toString.toLowerCase(java.util.Locale.ROOT) == t)
        .map(Load(_))
        .toRight(InvalidField("entryKey", "names an unknown store"))
    case _ => Left(InvalidField("entryKey", "must be manifest, step#NNN, or load#<store>"))

/** Status of a ledger row. RECORDED is the manifest row's only status; steps and loads move through
  * STARTED to SUCCEEDED or FAILED.
  */
enum LedgerStatus:
  case RECORDED, STARTED, SUCCEEDED, FAILED

/** One RunLedger row (PK `runId`, SK `entryKey`).
  *
  * @param detailJson
  *   a JSON object (at most 64 KiB): for the manifest row the run manifest or a reference to it (S3
  *   URI and SHA-256); for a step or load its parameters and per-file results.
  * @param itemCount
  *   items or records the step or load wrote, when it counts them.
  * @param retryCount
  *   retries of transient failures.
  * @param failureCount
  *   items or records rejected.
  * @param recordedAt
  *   ISO-8601 instant the row was written. Recorded data only; never part of any key or ID.
  */
final case class RunLedgerItem(
    runId: String,
    entryKey: LedgerEntryKey,
    status: LedgerStatus,
    detailJson: String,
    itemCount: Option[Long],
    retryCount: Long,
    failureCount: Long,
    recordedAt: String
):
  /** The manifest row is written once: with the condition that it does not exist. */
  def putCondition: PutCondition =
    if entryKey == LedgerEntryKey.Manifest then PutCondition.IF_NOT_EXISTS
    else PutCondition.UNCONDITIONAL

  def toItem: Map[String, AttributeValue] =
    Map(
      "runId" -> AttributeValue.S(runId),
      "entryKey" -> AttributeValue.S(entryKey.render),
      "status" -> AttributeValue.S(status.toString),
      "detailJson" -> AttributeValue.S(detailJson),
      "retryCount" -> num(retryCount),
      "failureCount" -> num(failureCount),
      "recordedAt" -> AttributeValue.S(recordedAt),
      DynamoContract.ContractVersionAttribute -> AttributeValue.S(DynamoContract.Version)
    ) ++ itemCount.map(c => "itemCount" -> num(c))

object RunLedgerItem:
  val Table: DynamoTable = DynamoTable.RUN_LEDGER

  def validate(r: RunLedgerItem): Vector[ValidationError] =
    val keyErrors = r.entryKey match
      case LedgerEntryKey.Step(n) if n < 0 || n > LedgerEntryKey.MaxStep =>
        Vector(InvalidField("entryKey", s"step number must be in [0, ${LedgerEntryKey.MaxStep}]"))
      case _ => Vector.empty
    val statusErrors =
      if r.entryKey == LedgerEntryKey.Manifest && r.status != LedgerStatus.RECORDED then
        Vector(InvalidField("status", "the manifest row has status RECORDED"))
      else if r.entryKey != LedgerEntryKey.Manifest && r.status == LedgerStatus.RECORDED then
        Vector(InvalidField("status", "only the manifest row has status RECORDED"))
      else Vector.empty
    id("runId", r.runId, "run ID")(IdFormats.RunIdForm.matches) ++ keyErrors ++ statusErrors ++
      jsonObject("detailJson", r.detailJson, DynamoContract.MaxJsonAttributeBytes) ++
      Vector(
        Option.when(r.itemCount.exists(_ < 0))(InvalidField("itemCount", "must be >= 0")),
        Option.when(r.retryCount < 0)(InvalidField("retryCount", "must be >= 0")),
        Option.when(r.failureCount < 0)(InvalidField("failureCount", "must be >= 0"))
      ).flatten ++ instant("recordedAt", r.recordedAt)

  def encode(r: RunLedgerItem): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(item: Map[String, AttributeValue]): Either[Vector[ValidationError], RunLedgerItem] =
    val rd = ItemReader(item)
    rd.contractVersion()
    val key = Option(rd.str("entryKey")).flatMap(k =>
      LedgerEntryKey.parse(k).fold(e => { rd.add(e); None }, Some(_))
    )
    val r = RunLedgerItem(
      rd.str("runId"),
      key.getOrElse(LedgerEntryKey.Manifest),
      rd.enumOf("status", LedgerStatus.values).getOrElse(LedgerStatus.RECORDED),
      rd.str("detailJson"),
      rd.optLong("itemCount"),
      rd.long("retryCount"),
      rd.long("failureCount"),
      rd.str("recordedAt")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))

// ---- EntityLinkCache ---------------------------------------------------------------------------

/** One EntityLinkCache row (PK `mentionId`, SK `researcherId`): how one author mention resolves to
  * one researcher, copied from a mention-resolution-v1 row. The table holds rows only for mentions
  * whose researcher is not UNMERGED ([[EntityLinkCacheItem.include]]): that is where identity
  * uncertainty lives. Written unconditionally: a reload writes identical items.
  *
  * @param policyVersion
  *   the graph policy version of the resolution (`provenance.policyVersion`).
  * @param graphRunId
  *   the graph run that produced the resolution (`provenance.runId`).
  */
final case class EntityLinkCacheItem(
    mentionId: String,
    researcherId: String,
    workId: String,
    authorPosition: Int,
    dblpPersonName: String,
    resolutionPath: ResolutionPath,
    mergeStatus: MergeStatus,
    resolutionStatus: MatchOutcome,
    confidence: Double,
    acceptedMatchPaths: Vector[MatchPath],
    acceptedDecisionCount: Long,
    unresolvedDecisionCount: Long,
    conflictDecisionCount: Long,
    rejectedDecisionCount: Long,
    policyVersion: String,
    graphRunId: String
):
  def putCondition: PutCondition = PutCondition.UNCONDITIONAL

  def toItem: Map[String, AttributeValue] = Map(
    "mentionId" -> AttributeValue.S(mentionId),
    "researcherId" -> AttributeValue.S(researcherId),
    "workId" -> AttributeValue.S(workId),
    "authorPosition" -> num(authorPosition.toLong),
    "dblpPersonName" -> AttributeValue.S(dblpPersonName),
    "resolutionPath" -> AttributeValue.S(resolutionPath.toString),
    "mergeStatus" -> AttributeValue.S(mergeStatus.toString),
    "resolutionStatus" -> AttributeValue.S(resolutionStatus.toString),
    "confidence" -> num(confidence),
    "acceptedMatchPaths" -> AttributeValue.L(
      acceptedMatchPaths.map(p => AttributeValue.S(p.toString))
    ),
    "acceptedDecisionCount" -> num(acceptedDecisionCount),
    "unresolvedDecisionCount" -> num(unresolvedDecisionCount),
    "conflictDecisionCount" -> num(conflictDecisionCount),
    "rejectedDecisionCount" -> num(rejectedDecisionCount),
    "policyVersion" -> AttributeValue.S(policyVersion),
    "graphRunId" -> AttributeValue.S(graphRunId),
    DynamoContract.ContractVersionAttribute -> AttributeValue.S(DynamoContract.Version)
  )

object EntityLinkCacheItem:
  val Table: DynamoTable = DynamoTable.ENTITY_LINK_CACHE

  /** Selection rule: only mentions whose researcher is not UNMERGED are cached. */
  def include(m: MentionResolution): Boolean = m.mergeStatus != MergeStatus.UNMERGED

  /** The cache row of a mention resolution; Left for an UNMERGED mention (never cached). */
  def from(m: MentionResolution): Either[Vector[ValidationError], EntityLinkCacheItem] =
    if !include(m) then
      Left(Vector(InvalidField("mergeStatus", "UNMERGED mentions are not cached")))
    else
      val p = Option(m.provenance)
      val item = EntityLinkCacheItem(
        m.mentionId,
        m.researcherId,
        m.workId,
        m.authorPosition,
        m.dblpPersonName,
        m.resolutionPath,
        m.mergeStatus,
        m.resolutionStatus,
        m.confidence,
        m.acceptedMatchPaths,
        m.acceptedDecisionCount,
        m.unresolvedDecisionCount,
        m.conflictDecisionCount,
        m.rejectedDecisionCount,
        p.flatMap(_.policyVersion).orNull,
        p.map(_.runId).orNull
      )
      encode(item).map(_ => item)

  def validate(r: EntityLinkCacheItem): Vector[ValidationError] =
    id("mentionId", r.mentionId, "mention ID")(IdFormats.MentionIdForm.matches) ++
      id("researcherId", r.researcherId, "researcher ID")(IdFormats.isResearcherId) ++
      id("workId", r.workId, "work ID")(IdFormats.isWorkId) ++
      id("graphRunId", r.graphRunId, "run ID")(IdFormats.RunIdForm.matches) ++
      Vector(
        Option.when(r.authorPosition < 0)(InvalidField("authorPosition", "must be >= 0")),
        Option.when(r.dblpPersonName == null || r.dblpPersonName.trim.isEmpty)(
          BlankField("dblpPersonName")
        ),
        Option.when(r.mergeStatus == MergeStatus.UNMERGED)(
          InvalidField("mergeStatus", "UNMERGED mentions are not cached")
        ),
        Option.when(r.resolutionStatus == MatchOutcome.REJECTED)(
          InvalidField("resolutionStatus", "is never REJECTED")
        ),
        Option.when(!(r.confidence >= 0.0 && r.confidence <= 1.0))(
          ConfidenceOutOfRange("confidence", r.confidence)
        ),
        Option.when(
          Seq(
            r.acceptedDecisionCount,
            r.unresolvedDecisionCount,
            r.conflictDecisionCount,
            r.rejectedDecisionCount
          ).exists(_ < 0)
        )(InvalidField("decisionCounts", "must be >= 0")),
        Option.when(r.policyVersion == null || r.policyVersion.trim.isEmpty)(
          BlankField("policyVersion")
        )
      ).flatten

  def encode(r: EntityLinkCacheItem): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(
      item: Map[String, AttributeValue]
  ): Either[Vector[ValidationError], EntityLinkCacheItem] =
    val rd = ItemReader(item)
    rd.contractVersion()
    val paths = rd.strList("acceptedMatchPaths").flatMap { s =>
      val p = MatchPath.values.find(_.toString == s)
      if p.isEmpty then rd.add(InvalidField("acceptedMatchPaths", "holds an unknown match path"))
      p
    }
    val r = EntityLinkCacheItem(
      rd.str("mentionId"),
      rd.str("researcherId"),
      rd.str("workId"),
      rd.int("authorPosition"),
      rd.str("dblpPersonName"),
      rd.enumOf("resolutionPath", ResolutionPath.values).getOrElse(ResolutionPath.DBLP_PERSON_NAME),
      rd.enumOf("mergeStatus", MergeStatus.values).getOrElse(MergeStatus.UNMERGED),
      rd.enumOf("resolutionStatus", MatchOutcome.values).getOrElse(MatchOutcome.ACCEPTED),
      rd.dbl("confidence"),
      paths,
      rd.long("acceptedDecisionCount"),
      rd.long("unresolvedDecisionCount"),
      rd.long("conflictDecisionCount"),
      rd.long("rejectedDecisionCount"),
      rd.str("policyVersion"),
      rd.str("graphRunId")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))

// ---- QuerySession ------------------------------------------------------------------------------

enum QuerySessionStatus:
  case RECEIVED, PLANNED, ANSWERED, FAILED

/** One QuerySession row (PK `queryId`, SK `sessionKey` = `session`). Disposable: `expiresAt` is the
  * DynamoDB TTL attribute (epoch seconds), `createdAt + ttlSeconds` with `ttlSeconds` from
  * `scholarchain.storage.dynamodb.querySessionTtlSeconds` (7 days). Holds no user text: only the
  * request's text hash and the validated query plan. Written unconditionally (state updates).
  */
final case class QuerySessionItem(
    queryId: String,
    status: QuerySessionStatus,
    createdAtEpochSeconds: Long,
    expiresAtEpochSeconds: Long,
    requestHash: Option[String],
    planJson: Option[String]
):
  def putCondition: PutCondition = PutCondition.UNCONDITIONAL

  def toItem: Map[String, AttributeValue] =
    Map(
      "queryId" -> AttributeValue.S(queryId),
      "sessionKey" -> AttributeValue.S(QuerySessionItem.SessionKey),
      "status" -> AttributeValue.S(status.toString),
      "createdAt" -> num(createdAtEpochSeconds),
      "expiresAt" -> num(expiresAtEpochSeconds),
      DynamoContract.ContractVersionAttribute -> AttributeValue.S(DynamoContract.Version)
    ) ++ requestHash.map(h => "requestHash" -> AttributeValue.S(h)) ++
      planJson.map(p => "planJson" -> AttributeValue.S(p))

object QuerySessionItem:
  val Table: DynamoTable = DynamoTable.QUERY_SESSION
  val SessionKey: String = "session"

  def create(
      queryId: String,
      status: QuerySessionStatus,
      createdAtEpochSeconds: Long,
      ttlSeconds: Long,
      requestHash: Option[String],
      planJson: Option[String]
  ): Either[Vector[ValidationError], QuerySessionItem] =
    if ttlSeconds <= 0 then Left(Vector(InvalidField("ttlSeconds", "must be > 0")))
    else
      val r = QuerySessionItem(
        queryId,
        status,
        createdAtEpochSeconds,
        createdAtEpochSeconds + ttlSeconds,
        requestHash,
        planJson
      )
      encode(r).map(_ => r)

  def validate(r: QuerySessionItem): Vector[ValidationError] =
    id("queryId", r.queryId, "token ID")(IdFormats.Token.matches) ++
      Vector(
        Option.when(r.createdAtEpochSeconds < 0)(InvalidField("createdAt", "must be >= 0")),
        Option.when(r.expiresAtEpochSeconds <= r.createdAtEpochSeconds)(
          InvalidField("expiresAt", "must be after createdAt")
        ),
        Option.when(r.requestHash.exists(h => h == null || !IdFormats.TextHashForm.matches(h)))(
          MalformedStableId(
            "requestHash",
            r.requestHash.map(String.valueOf).getOrElse(""),
            "text hash"
          )
        )
      ).flatten ++
      r.planJson.toVector.flatMap(p =>
        jsonObject("planJson", p, DynamoContract.MaxJsonAttributeBytes)
      )

  def encode(r: QuerySessionItem): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(
      item: Map[String, AttributeValue]
  ): Either[Vector[ValidationError], QuerySessionItem] =
    val rd = ItemReader(item)
    rd.contractVersion()
    val key = rd.str("sessionKey")
    if key != null && key != SessionKey then rd.add(InvalidField("sessionKey", "must be session"))
    val r = QuerySessionItem(
      rd.str("queryId"),
      rd.enumOf("status", QuerySessionStatus.values).getOrElse(QuerySessionStatus.RECEIVED),
      rd.long("createdAt"),
      rd.long("expiresAt"),
      rd.optStr("requestHash"),
      rd.optStr("planJson")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))

// ---- EvidenceBundle ----------------------------------------------------------------------------

/** One EvidenceBundle row (PK `queryId`, SK `evidenceId`): one evidence item of a query's bundle,
  * kept for audit (no TTL). Written with IF_NOT_EXISTS: an audit record is never overwritten.
  *
  * @param itemJson
  *   the wire-encoded EvidenceItem (evidence-v2), validated on write and read.
  * @param bundleProvenanceJson
  *   the bundle's provenance (uPickle JSON of `EvidenceBundle.provenance`).
  */
final case class EvidenceBundleItem(
    queryId: String,
    evidenceId: String,
    bundleId: String,
    evidenceType: EvidenceType,
    itemJson: String,
    bundleProvenanceJson: String,
    recordedAt: String
):
  def putCondition: PutCondition = PutCondition.IF_NOT_EXISTS

  def toItem: Map[String, AttributeValue] = Map(
    "queryId" -> AttributeValue.S(queryId),
    "evidenceId" -> AttributeValue.S(evidenceId),
    "bundleId" -> AttributeValue.S(bundleId),
    "evidenceType" -> AttributeValue.S(evidenceType.toString),
    "itemJson" -> AttributeValue.S(itemJson),
    "bundleProvenanceJson" -> AttributeValue.S(bundleProvenanceJson),
    "recordedAt" -> AttributeValue.S(recordedAt),
    DynamoContract.ContractVersionAttribute -> AttributeValue.S(DynamoContract.Version)
  )

object EvidenceBundleItem:
  val Table: DynamoTable = DynamoTable.EVIDENCE_BUNDLE

  /** One row per evidence item of a valid bundle. */
  def fromBundle(
      bundle: EvidenceBundle,
      recordedAt: String
  ): Either[Vector[ValidationError], Vector[EvidenceBundleItem]] =
    Wire.encode(bundle).flatMap { _ =>
      val provenance = upickle.default.write(bundle.provenance)
      bundle.items.foldLeft[Either[Vector[ValidationError], Vector[EvidenceBundleItem]]](
        Right(Vector.empty)
      ) { (acc, item) =>
        for
          done <- acc
          json <- Wire.encode(item)
          row = EvidenceBundleItem(
            bundle.queryId,
            item.evidenceId,
            bundle.bundleId,
            item.evidenceType,
            json,
            provenance,
            recordedAt
          )
          _ <- encode(row)
        yield done :+ row
      }
    }

  def validate(r: EvidenceBundleItem): Vector[ValidationError] =
    val base =
      id("queryId", r.queryId, "token ID")(IdFormats.Token.matches) ++
        id("evidenceId", r.evidenceId, "evidence ID")(IdFormats.EvidenceIdForm.matches) ++
        id("bundleId", r.bundleId, "evidence bundle ID")(IdFormats.EvidenceBundleIdForm.matches) ++
        instant("recordedAt", r.recordedAt) ++
        jsonObject(
          "bundleProvenanceJson",
          r.bundleProvenanceJson,
          DynamoContract.MaxJsonAttributeBytes
        )
    val item =
      if r.itemJson == null then Vector(BlankField("itemJson"))
      else if DynamoContract.utf8Length(r.itemJson) > DynamoContract.MaxEvidenceItemJsonBytes then
        Vector(
          InvalidField(
            "itemJson",
            s"must be at most ${DynamoContract.MaxEvidenceItemJsonBytes} bytes"
          )
        )
      else
        Wire.decode[EvidenceItem](r.itemJson) match
          case Left(es) => es
          case Right(e) =>
            Vector(
              Option.when(e.evidenceId != r.evidenceId)(
                InvalidField("itemJson", "evidenceId differs from the sort key")
              ),
              Option.when(e.evidenceType != r.evidenceType)(
                InvalidField("itemJson", "evidenceType differs from the item's evidenceType")
              )
            ).flatten
    base ++ item

  def encode(r: EvidenceBundleItem): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(
      item: Map[String, AttributeValue]
  ): Either[Vector[ValidationError], EvidenceBundleItem] =
    val rd = ItemReader(item)
    rd.contractVersion()
    val r = EvidenceBundleItem(
      rd.str("queryId"),
      rd.str("evidenceId"),
      rd.str("bundleId"),
      rd.enumOf("evidenceType", EvidenceType.values).getOrElse(EvidenceType.SOURCE_RECORD),
      rd.str("itemJson"),
      rd.str("bundleProvenanceJson"),
      rd.str("recordedAt")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))

// ---- ArtifactRegistry --------------------------------------------------------------------------

/** Kind of a registered artifact (the ArtifactRegistry partition key value). */
enum ArtifactKind:
  /** A graph table data file listed in a load manifest. */
  case GRAPH_TABLE_FILE

  /** A Phase 7 load file listed in `load-files-manifest.json`. */
  case LOAD_FILE

  /** `graph-run-manifest.json` of a graph run. */
  case GRAPH_RUN_MANIFEST

  /** One store's `load-manifests/<target>.json` of a graph run. */
  case LOAD_MANIFEST

  /** `load-files-manifest.json` of a load-file export. */
  case LOAD_FILES_MANIFEST

/** One ArtifactRegistry row (PK `artifactKind`, SK `artifactId`). Artifacts are immutable, so the
  * row is written with IF_NOT_EXISTS: the same ID can never point at different bytes.
  *
  * @param artifactId
  *   the artifact's path relative to its local output root (graph output root for graph files and
  *   manifests, load output root for load files); it starts with `run=<hex of graphRunId>/`.
  * @param s3Uri
  *   `s3://<bucket>/<key>` with the key from [[S3Layout]].
  * @param schemaVersion
  *   the record schema version (graph tables, manifests) or storage contract version (load files)
  *   the artifact follows.
  */
final case class ArtifactRegistryItem(
    artifactKind: ArtifactKind,
    artifactId: String,
    s3Uri: String,
    sha256: String,
    schemaVersion: String,
    graphRunId: String,
    bytes: Long,
    rowCount: Option[Long]
):
  def putCondition: PutCondition = PutCondition.IF_NOT_EXISTS

  def toItem: Map[String, AttributeValue] =
    Map(
      "artifactKind" -> AttributeValue.S(artifactKind.toString),
      "artifactId" -> AttributeValue.S(artifactId),
      "s3Uri" -> AttributeValue.S(s3Uri),
      "sha256" -> AttributeValue.S(sha256),
      "schemaVersion" -> AttributeValue.S(schemaVersion),
      "graphRunId" -> AttributeValue.S(graphRunId),
      "bytes" -> num(bytes),
      DynamoContract.ContractVersionAttribute -> AttributeValue.S(DynamoContract.Version)
    ) ++ rowCount.map(n => "rowCount" -> num(n))

object ArtifactRegistryItem:
  val Table: DynamoTable = DynamoTable.ARTIFACT_REGISTRY

  private val S3UriForm = "s3://([a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9])/(.+)".r
  private val VersionForm = "[a-z0-9][a-z0-9.\\-]*".r

  def validate(r: ArtifactRegistryItem): Vector[ValidationError] =
    val runPrefix =
      Option(r.graphRunId)
        .filter(IdFormats.RunIdForm.matches)
        .map(id => s"run=${id.stripPrefix("sc:run:")}/")
    val idOk = r.artifactId != null && runPrefix.exists(r.artifactId.startsWith) &&
      r.artifactId.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..") &&
      r.artifactId.forall(ch => ch > ' ' && ch != '\u007f' && ch != '\\')
    val uriErrors = r.s3Uri match
      case S3UriForm(_, key) => S3Layout.validateKey(key)
      case _                 => Vector(InvalidField("s3Uri", "must be s3://<bucket>/<key>"))
    id("graphRunId", r.graphRunId, "run ID")(IdFormats.RunIdForm.matches) ++
      Vector(
        Option.when(r.artifactKind == null)(BlankField("artifactKind")),
        Option.when(!idOk)(
          InvalidField("artifactId", "must be a relative path under run=<hex of graphRunId>/")
        ),
        Option.when(r.schemaVersion == null || !VersionForm.matches(r.schemaVersion))(
          InvalidField("schemaVersion", "must be a schema or contract version")
        ),
        Option.when(r.bytes < 0)(InvalidField("bytes", "must be >= 0")),
        Option.when(r.rowCount.exists(_ < 0))(InvalidField("rowCount", "must be >= 0"))
      ).flatten ++ uriErrors ++
      id("sha256", r.sha256, "SHA-256 (64 lower-case hex)")(IdFormats.Sha256Hex.matches)

  def encode(
      r: ArtifactRegistryItem
  ): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(
      item: Map[String, AttributeValue]
  ): Either[Vector[ValidationError], ArtifactRegistryItem] =
    val rd = ItemReader(item)
    rd.contractVersion()
    val r = ArtifactRegistryItem(
      rd.enumOf("artifactKind", ArtifactKind.values).getOrElse(ArtifactKind.LOAD_FILE),
      rd.str("artifactId"),
      rd.str("s3Uri"),
      rd.str("sha256"),
      rd.str("schemaVersion"),
      rd.str("graphRunId"),
      rd.long("bytes"),
      rd.optLong("rowCount")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))
