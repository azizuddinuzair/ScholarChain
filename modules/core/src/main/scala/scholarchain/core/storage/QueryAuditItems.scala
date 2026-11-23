package scholarchain.core.storage

import scala.util.control.NonFatal

import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.ids.{EvidenceBundleId, IdFormats}
import scholarchain.core.model.Provenance
import scholarchain.core.runtime.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.{SchemaVersions, Wire}

import DynamoContract.num
import ItemChecks.*

/** dynamodb-query-audit-v1: how a query's audit record (query-audit-v4) and evidence bundle
  * (query-evidence-bundle-v1) are stored in the existing QuerySession and EvidenceBundle tables.
  *
  * Since the pre-emptive routing before Phase 9 step 5, the audit item held query-audit-v2 (plan
  * optional, request and question hashes inside the JSON); since Phase 9 repair 04 it held
  * query-audit-v3 (adds `llmFailures` inside the JSON); since Phase 9 repair 05 it holds
  * query-audit-v4 (adds `llmCalls` inside the JSON); since Phase 10 Session B repair 02 it holds
  * query-audit-v4 (no trace ID) or query-audit-v5 (adds `traceId` inside the JSON). The item
  * layout, its projected attributes, and every rule below are unchanged, so the contract version
  * stays: the `auditSchemaVersion` attribute names the record version, and a query-audit-v1, -v2,
  * or -v3 item is rejected as UnsupportedSchemaVersion. An unplanned audit (no plan) still has
  * `graphRunId` (the graph run the workflow serves) and no `evidenceBundleId`.
  *
  * The tables, key attributes, and dynamodb-items-v1 item types are unchanged. The new item types
  * carry `contractVersion` = `dynamodb-query-audit-v1`, so a dynamodb-items-v1 reader rejects them
  * (UnsupportedSchemaVersion) instead of misreading them, and the other way round.
  *
  * | Item type                         | Table          | Partition key | Sort key value                                   |
  * |:----------------------------------|:---------------|:--------------|:-------------------------------------------------|
  * | [[QueryAuditItem]]                | QuerySession   | `queryId`     | `sessionKey` = `audit`                           |
  * | [[QueryEvidenceBundleHeaderItem]] | EvidenceBundle | `queryId`     | `evidenceId` = `bundle`                          |
  * | [[QueryEvidenceRowItem]]          | EvidenceBundle | `queryId`     | `evidenceId` = the query-evidence-v1 evidence ID |
  *
  * Write rules:
  *   - Every item type is written IF_NOT_EXISTS: an audit record is never overwritten. An identical
  *     rewrite (ignoring [[VolatileAttributes]]) is a no-op; any other existing item is a conflict.
  *   - A bundle is written item rows first, header last. The header is the commit marker:
  *     [[QueryEvidenceBundleRows.assemble]] refuses a header whose rows are not all present.
  *   - The audit item has no `expiresAt`, so the QuerySession TTL never deletes it; a stored audit
  *     item that carries `expiresAt` is rejected.
  *   - JSON attributes hold canonical JSON ([[canonicalJson]]: compact, object keys sorted at every
  *     depth), so the same record always gives byte-identical items.
  *   - One query's EvidenceBundle partition holds rows of one contract only: dynamodb-items-v1
  *     EvidenceBundleItem rows or dynamodb-query-audit-v1 rows, never both. [[classify]] tells them
  *     apart for a reader that meets an unknown partition.
  *
  * Size limits (on top of [[DynamoContract.checkLimits]]: partition key at most 2,048 bytes, sort
  * key at most 1,024 bytes, item at most 400 KB): `auditJson` at most [[MaxAuditJsonBytes]],
  * `itemJson` at most [[DynamoContract.MaxEvidenceItemJsonBytes]], `provenanceJson` at most
  * [[DynamoContract.MaxJsonAttributeBytes]]. A record that does not fit is refused, never
  * truncated.
  */
object QueryAuditContract:
  val Version: String = StorageContractVersions.DynamoDbQueryAudit

  /** Sort key value (`sessionKey`) of the audit item in the QuerySession table. */
  val AuditSessionKey: String = "audit"

  /** Sort key value (`evidenceId`) of the bundle header in the EvidenceBundle table. It never
    * matches the evidence ID form, so it cannot collide with an evidence row.
    */
  val BundleHeaderKey: String = "bundle"

  /** Largest canonical query-audit JSON kept in one audit item. */
  val MaxAuditJsonBytes: Int = 350 * 1024

  /** Attributes that only record when an item was written. The audit item has none: its
    * `recordedAt` is a projection of the record's own field.
    */
  val VolatileAttributes: Map[QueryAuditItemKind, Set[String]] = Map(
    QueryAuditItemKind.AUDIT -> Set.empty,
    QueryAuditItemKind.QUERY_EVIDENCE_BUNDLE_HEADER -> Set("recordedAt"),
    QueryAuditItemKind.QUERY_EVIDENCE_ROW -> Set("recordedAt")
  )

  /** Compact JSON with object keys sorted at every depth. */
  def canonicalJson(json: String): Either[String, String] =
    def sortKeys(v: ujson.Value): ujson.Value = v match
      case ujson.Obj(m)  => ujson.Obj.from(m.toVector.sortBy(_._1).map((k, x) => k -> sortKeys(x)))
      case ujson.Arr(xs) => ujson.Arr(xs.map(sortKeys).toSeq*)
      case other         => other
    try Right(ujson.write(sortKeys(ujson.read(json))))
    catch case NonFatal(e) => Left(String.valueOf(e.getMessage))

  private[storage] def canonicalCheck(field: String, json: String): Vector[ValidationError] =
    canonicalJson(json) match
      case Left(_)               => Vector(InvalidField(field, "must be JSON"))
      case Right(c) if c == json => Vector.empty
      case Right(_)              =>
        Vector(InvalidField(field, "must be canonical JSON (compact, keys sorted)"))

  private def sortKey(table: DynamoTable, item: Map[String, AttributeValue]): Option[String] =
    item.get(table.sortKey).collect { case AttributeValue.S(s) => s }

  /** Which item type a stored item of the QuerySession or EvidenceBundle table is, from its
    * `contractVersion` and sort key. Left for any other table or an unrecognisable item.
    */
  def classify(
      table: DynamoTable,
      item: Map[String, AttributeValue]
  ): Either[ValidationError, QueryAuditItemKind] =
    val version = item.get(DynamoContract.ContractVersionAttribute).collect {
      case AttributeValue.S(s) => s
    }
    val key = sortKey(table, item)
    def unknown = Left(InvalidField(table.logicalName, "item matches no known item type"))
    (table, version, key) match
      case (
            DynamoTable.QUERY_SESSION,
            Some(DynamoContract.Version),
            Some(QuerySessionItem.SessionKey)
          ) =>
        Right(QueryAuditItemKind.SESSION)
      case (DynamoTable.QUERY_SESSION, Some(Version), Some(AuditSessionKey)) =>
        Right(QueryAuditItemKind.AUDIT)
      case (DynamoTable.EVIDENCE_BUNDLE, Some(DynamoContract.Version), Some(k))
          if IdFormats.EvidenceIdForm.matches(k) =>
        Right(QueryAuditItemKind.EVIDENCE_ITEM_V1)
      case (DynamoTable.EVIDENCE_BUNDLE, Some(Version), Some(BundleHeaderKey)) =>
        Right(QueryAuditItemKind.QUERY_EVIDENCE_BUNDLE_HEADER)
      case (DynamoTable.EVIDENCE_BUNDLE, Some(Version), Some(k))
          if IdFormats.EvidenceIdForm.matches(k) =>
        Right(QueryAuditItemKind.QUERY_EVIDENCE_ROW)
      case (DynamoTable.QUERY_SESSION | DynamoTable.EVIDENCE_BUNDLE, _, _) => unknown
      case _                                                               =>
        Left(InvalidField("table", s"${table.logicalName} holds no query-audit items"))

  /** Consistency of an audit record with the bundle it names: same query and graph run, the same
    * bundle ID, and exactly the bundle's evidence IDs. With no bundle, the record names none.
    */
  def crossCheck(
      audit: QueryAuditRecord,
      bundle: Option[QueryEvidenceBundle]
  ): Vector[ValidationError] =
    bundle match
      case None =>
        Vector(
          Option.when(audit.evidenceBundleId.isDefined)(
            InvalidField("evidenceBundleId", "names a bundle, but no bundle was given")
          ),
          Option.when(audit.evidenceIds.nonEmpty)(
            InvalidField("evidenceIds", "lists evidence, but no bundle was given")
          )
        ).flatten
      case Some(b) =>
        Vector(
          Option.when(audit.queryId != b.queryId)(
            InvalidField("queryId", "must be the bundle's queryId")
          ),
          Option.when(!audit.evidenceBundleId.contains(b.bundleId))(
            InvalidField("evidenceBundleId", "must be the bundle's bundleId")
          ),
          Option.when(audit.graphRunId != b.graphRunId)(
            InvalidField("graphRunId", "must be the bundle's graphRunId")
          ),
          Option.when(audit.evidenceIds.toSet != b.allEvidence.map(_.evidenceId).toSet)(
            InvalidField("evidenceIds", "must be exactly the bundle's evidence IDs")
          )
        ).flatten

/** Item types of the QuerySession and EvidenceBundle tables across both contracts. */
enum QueryAuditItemKind:
  /** dynamodb-items-v1 QuerySessionItem (`sessionKey` = `session`). */
  case SESSION

  /** dynamodb-items-v1 EvidenceBundleItem (an evidence-v2 row). */
  case EVIDENCE_ITEM_V1

  /** dynamodb-query-audit-v1 [[QueryAuditItem]]. */
  case AUDIT

  /** dynamodb-query-audit-v1 [[QueryEvidenceBundleHeaderItem]]. */
  case QUERY_EVIDENCE_BUNDLE_HEADER

  /** dynamodb-query-audit-v1 [[QueryEvidenceRowItem]]. */
  case QUERY_EVIDENCE_ROW

// ---- QuerySession: the audit item --------------------------------------------------------------

/** The audit record of one query (PK `queryId`, SK `sessionKey` = `audit`, QuerySession table).
  * IF_NOT_EXISTS, no TTL attribute.
  *
  * @param auditJson
  *   the canonical JSON of the query-audit-v4 or query-audit-v5 record, validated on write and
  *   read.
  * @param auditSchemaVersion
  *   the record's schema version (`query-audit-v4` without a trace ID, `query-audit-v5` with one,
  *   Phase 10 Session B repair 02); any other version, including the retired `query-audit-v1`,
  *   `query-audit-v2`, and `query-audit-v3`, is rejected.
  * @param graphRunId
  *   projection of the record's `graphRunId` (must equal it).
  * @param evidenceBundleId
  *   projection of the record's `evidenceBundleId` (must equal it).
  * @param answerHash
  *   projection of the record's `answerHash` (must equal it).
  * @param abstained
  *   projection of the record's `abstained` (must equal it).
  * @param recordedAt
  *   projection of the record's `recordedAt` (must equal it).
  */
final case class QueryAuditItem(
    queryId: String,
    auditSchemaVersion: String,
    auditJson: String,
    graphRunId: String,
    evidenceBundleId: Option[String],
    answerHash: String,
    abstained: Boolean,
    recordedAt: String
):
  def putCondition: PutCondition = PutCondition.IF_NOT_EXISTS

  def record: Either[Vector[ValidationError], QueryAuditRecord] =
    Wire.decode[QueryAuditRecord](auditJson)

  def toItem: Map[String, AttributeValue] =
    Map(
      "queryId" -> AttributeValue.S(queryId),
      "sessionKey" -> AttributeValue.S(QueryAuditContract.AuditSessionKey),
      "auditSchemaVersion" -> AttributeValue.S(auditSchemaVersion),
      "auditJson" -> AttributeValue.S(auditJson),
      "graphRunId" -> AttributeValue.S(graphRunId),
      "answerHash" -> AttributeValue.S(answerHash),
      "abstained" -> AttributeValue.BOOL(abstained),
      "recordedAt" -> AttributeValue.S(recordedAt),
      DynamoContract.ContractVersionAttribute -> AttributeValue.S(QueryAuditContract.Version)
    ) ++ evidenceBundleId.map(b => "evidenceBundleId" -> AttributeValue.S(b))

object QueryAuditItem:
  val Table: DynamoTable = DynamoTable.QUERY_SESSION

  /** The audit item of a valid record. */
  def from(record: QueryAuditRecord): Either[Vector[ValidationError], QueryAuditItem] =
    for
      json <- Wire.encode(record)
      canonical <- QueryAuditContract
        .canonicalJson(json)
        .left
        .map(m => Vector(MalformedJson("QueryAuditRecord", m)))
      item = QueryAuditItem(
        record.queryId,
        record.schemaVersion,
        canonical,
        record.graphRunId,
        record.evidenceBundleId,
        record.answerHash,
        record.abstained,
        record.recordedAt
      )
      _ <- encode(item)
    yield item

  def validate(r: QueryAuditItem): Vector[ValidationError] =
    val base =
      id("queryId", r.queryId, "token ID")(s => IdFormats.Token.matches(s)) ++
        Vector(
          Option.when(!QueryAuditRecord.SupportedVersions.contains(r.auditSchemaVersion))(
            UnsupportedSchemaVersion(
              "QueryAuditRecord",
              String.valueOf(r.auditSchemaVersion),
              QueryAuditRecord.SupportedVersions
            )
          ),
          Option.when(r.evidenceBundleId == null)(BlankField("evidenceBundleId"))
        ).flatten
    val json =
      if r.auditJson == null then Vector(BlankField("auditJson"))
      else if DynamoContract.utf8Length(r.auditJson) > QueryAuditContract.MaxAuditJsonBytes then
        Vector(
          InvalidField(
            "auditJson",
            s"must be at most ${QueryAuditContract.MaxAuditJsonBytes} bytes"
          )
        )
      else
        QueryAuditContract.canonicalCheck("auditJson", r.auditJson) ++
          (Wire.decode[QueryAuditRecord](r.auditJson) match
            case Left(es) => es
            case Right(a) =>
              Vector(
                Option.when(a.queryId != r.queryId)(
                  InvalidField("auditJson", "queryId differs from the partition key")
                ),
                Option.when(a.schemaVersion != r.auditSchemaVersion)(
                  InvalidField("auditJson", "schemaVersion differs from auditSchemaVersion")
                ),
                Option.when(a.graphRunId != r.graphRunId)(
                  InvalidField("auditJson", "graphRunId differs from the item's graphRunId")
                ),
                Option.when(r.evidenceBundleId != null && a.evidenceBundleId != r.evidenceBundleId)(
                  InvalidField("auditJson", "evidenceBundleId differs from the item's")
                ),
                Option.when(a.answerHash != r.answerHash)(
                  InvalidField("auditJson", "answerHash differs from the item's answerHash")
                ),
                Option.when(a.abstained != r.abstained)(
                  InvalidField("auditJson", "abstained differs from the item's abstained")
                ),
                Option.when(a.recordedAt != r.recordedAt)(
                  InvalidField("auditJson", "recordedAt differs from the item's recordedAt")
                )
              ).flatten)
    base ++ json

  def encode(r: QueryAuditItem): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(item: Map[String, AttributeValue]): Either[Vector[ValidationError], QueryAuditItem] =
    val rd = ItemReader(item)
    rd.contractVersionIs(QueryAuditContract.Version)
    val key = rd.str("sessionKey")
    if key != null && key != QueryAuditContract.AuditSessionKey then
      rd.add(InvalidField("sessionKey", s"must be ${QueryAuditContract.AuditSessionKey}"))
    rd.absent("expiresAt", "an audit item never carries the TTL attribute")
    val r = QueryAuditItem(
      rd.str("queryId"),
      rd.str("auditSchemaVersion"),
      rd.str("auditJson"),
      rd.str("graphRunId"),
      rd.optStr("evidenceBundleId"),
      rd.str("answerHash"),
      rd.bool("abstained"),
      rd.str("recordedAt")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))

// ---- EvidenceBundle: header and rows -----------------------------------------------------------

/** The bundle section an evidence row belongs to. */
enum QueryEvidenceSection:
  case GRAPH, SEMANTIC

/** The bundle-level fields of one query-evidence-bundle-v1 bundle (PK `queryId`, SK `evidenceId` =
  * `bundle`, EvidenceBundle table). IF_NOT_EXISTS; written after every row of the bundle.
  *
  * @param graphEvidenceIds
  *   the graph section's evidence IDs in bundle order.
  * @param semanticEvidenceIds
  *   the semantic section's evidence IDs in bundle order.
  * @param droppedEvidenceIds
  *   the bundle's `droppedEvidenceIds`, in drop order.
  * @param provenanceJson
  *   canonical JSON of the bundle's provenance.
  * @param recordedAt
  *   ISO-8601 instant the header was written (volatile; not part of the bundle).
  */
final case class QueryEvidenceBundleHeaderItem(
    queryId: String,
    bundleSchemaVersion: String,
    bundleId: String,
    graphRunId: String,
    graphEvidenceIds: Vector[String],
    semanticEvidenceIds: Vector[String],
    droppedEvidenceIds: Vector[String],
    queryEmbeddingInputType: Option[EmbeddingInputType],
    contextTokenBudget: Int,
    estimatedTokens: Int,
    truncationPolicyVersion: String,
    provenanceJson: String,
    recordedAt: String
):
  def putCondition: PutCondition = PutCondition.IF_NOT_EXISTS

  def itemCount: Int = graphEvidenceIds.size + semanticEvidenceIds.size

  def toItem: Map[String, AttributeValue] =
    def ids(xs: Vector[String]) = AttributeValue.L(xs.map(AttributeValue.S(_)))
    Map(
      "queryId" -> AttributeValue.S(queryId),
      "evidenceId" -> AttributeValue.S(QueryAuditContract.BundleHeaderKey),
      "bundleSchemaVersion" -> AttributeValue.S(bundleSchemaVersion),
      "bundleId" -> AttributeValue.S(bundleId),
      "graphRunId" -> AttributeValue.S(graphRunId),
      "graphEvidenceIds" -> ids(graphEvidenceIds),
      "semanticEvidenceIds" -> ids(semanticEvidenceIds),
      "droppedEvidenceIds" -> ids(droppedEvidenceIds),
      "itemCount" -> num(itemCount.toLong),
      "contextTokenBudget" -> num(contextTokenBudget.toLong),
      "estimatedTokens" -> num(estimatedTokens.toLong),
      "truncationPolicyVersion" -> AttributeValue.S(truncationPolicyVersion),
      "provenanceJson" -> AttributeValue.S(provenanceJson),
      "recordedAt" -> AttributeValue.S(recordedAt),
      DynamoContract.ContractVersionAttribute -> AttributeValue.S(QueryAuditContract.Version)
    ) ++ queryEmbeddingInputType.map(t => "queryEmbeddingInputType" -> AttributeValue.S(t.toString))

object QueryEvidenceBundleHeaderItem:
  val Table: DynamoTable = DynamoTable.EVIDENCE_BUNDLE

  def validate(r: QueryEvidenceBundleHeaderItem): Vector[ValidationError] =
    if r.graphEvidenceIds == null || r.semanticEvidenceIds == null ||
      r.droppedEvidenceIds == null || r.queryEmbeddingInputType == null
    then return Vector(BlankField("evidence ID lists or queryEmbeddingInputType"))
    val all = r.graphEvidenceIds ++ r.semanticEvidenceIds
    val idErrors =
      (all ++ r.droppedEvidenceIds).flatMap(e =>
        id("evidenceIds", e, "evidence ID")(IdFormats.EvidenceIdForm.matches)
      )
    val bundleIdErrors =
      id("bundleId", r.bundleId, "evidence bundle ID")(IdFormats.EvidenceBundleIdForm.matches) match
        case es if es.nonEmpty => es
        case _                 =>
          if r.queryId != null && idErrors.isEmpty then
            val expected = EvidenceBundleId.of(r.queryId, all)
            if expected != r.bundleId then
              Vector(StableIdMismatch("bundleId", r.bundleId, expected))
            else Vector.empty
          else Vector.empty
    val provenance =
      jsonObject("provenanceJson", r.provenanceJson, DynamoContract.MaxJsonAttributeBytes) match
        case es if es.nonEmpty => es
        case _                 =>
          QueryAuditContract.canonicalCheck("provenanceJson", r.provenanceJson) ++
            (try
              upickle.default.read[Provenance](r.provenanceJson)
              Vector.empty
            catch
              case NonFatal(_) =>
                Vector(InvalidField("provenanceJson", "must be a provenance object")))
    id("queryId", r.queryId, "token ID")(s => IdFormats.Token.matches(s)) ++
      id("graphRunId", r.graphRunId, "run ID")(IdFormats.RunIdForm.matches) ++
      Vector(
        Option.when(r.bundleSchemaVersion != SchemaVersions.QueryEvidenceBundle)(
          UnsupportedSchemaVersion(
            "QueryEvidenceBundle",
            String.valueOf(r.bundleSchemaVersion),
            Set(SchemaVersions.QueryEvidenceBundle)
          )
        ),
        Option.when(all.distinct.size != all.size)(
          InvalidField("evidenceIds", "must be distinct across both sections")
        ),
        Option.when(
          r.droppedEvidenceIds.distinct.size != r.droppedEvidenceIds.size ||
            r.droppedEvidenceIds.exists(all.contains)
        )(InvalidField("droppedEvidenceIds", "must be distinct and not kept in the bundle")),
        Option.when(r.semanticEvidenceIds.nonEmpty && r.queryEmbeddingInputType.isEmpty)(
          InvalidField("queryEmbeddingInputType", "required when semantic evidence is present")
        ),
        Option.when(r.contextTokenBudget < 1)(InvalidField("contextTokenBudget", "must be >= 1")),
        Option.when(r.estimatedTokens < 0 || r.estimatedTokens > r.contextTokenBudget)(
          InvalidField("estimatedTokens", "must be in [0, contextTokenBudget]")
        ),
        Option.when(
          r.truncationPolicyVersion == null ||
            !IdFormats.IdentityVersion.r.matches(r.truncationPolicyVersion)
        )(InvalidField("truncationPolicyVersion", "must be a version"))
      ).flatten ++ idErrors ++ bundleIdErrors ++ provenance ++ instant("recordedAt", r.recordedAt)

  def encode(
      r: QueryEvidenceBundleHeaderItem
  ): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(
      item: Map[String, AttributeValue]
  ): Either[Vector[ValidationError], QueryEvidenceBundleHeaderItem] =
    val rd = ItemReader(item)
    rd.contractVersionIs(QueryAuditContract.Version)
    val key = rd.str("evidenceId")
    if key != null && key != QueryAuditContract.BundleHeaderKey then
      rd.add(InvalidField("evidenceId", s"must be ${QueryAuditContract.BundleHeaderKey}"))
    val inputType = rd.optStr("queryEmbeddingInputType").flatMap { s =>
      val t = EmbeddingInputType.values.find(_.toString == s)
      if t.isEmpty then rd.add(InvalidField("queryEmbeddingInputType", "is not a known value"))
      t
    }
    val r = QueryEvidenceBundleHeaderItem(
      rd.str("queryId"),
      rd.str("bundleSchemaVersion"),
      rd.str("bundleId"),
      rd.str("graphRunId"),
      rd.strList("graphEvidenceIds"),
      rd.strList("semanticEvidenceIds"),
      rd.strList("droppedEvidenceIds"),
      inputType,
      rd.int("contextTokenBudget"),
      rd.int("estimatedTokens"),
      rd.str("truncationPolicyVersion"),
      rd.str("provenanceJson"),
      rd.str("recordedAt")
    )
    val count = rd.int("itemCount")
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors)
    else if count != r.itemCount then
      Left(Vector(InvalidField("itemCount", "must equal the number of listed evidence IDs")))
    else finish(Table, r, item, validate(r))

/** One evidence item of a query-evidence-bundle-v1 bundle (PK `queryId`, SK `evidenceId`,
  * EvidenceBundle table). IF_NOT_EXISTS. GetItem(queryId, evidenceId) reads one cited item.
  *
  * @param section
  *   GRAPH or SEMANTIC; must match the item's evidence type.
  * @param position
  *   the item's 0-based index in its section.
  * @param itemJson
  *   canonical JSON of the query-evidence-v1 item, validated on write and read.
  * @param recordedAt
  *   ISO-8601 instant the row was written (volatile; not part of the item).
  */
final case class QueryEvidenceRowItem(
    queryId: String,
    evidenceId: String,
    bundleId: String,
    section: QueryEvidenceSection,
    position: Int,
    evidenceType: QueryEvidenceType,
    itemJson: String,
    recordedAt: String
):
  def putCondition: PutCondition = PutCondition.IF_NOT_EXISTS

  def evidence: Either[Vector[ValidationError], QueryEvidence] =
    Wire.decode[QueryEvidence](itemJson)

  def toItem: Map[String, AttributeValue] = Map(
    "queryId" -> AttributeValue.S(queryId),
    "evidenceId" -> AttributeValue.S(evidenceId),
    "bundleId" -> AttributeValue.S(bundleId),
    "section" -> AttributeValue.S(section.toString),
    "position" -> num(position.toLong),
    "evidenceType" -> AttributeValue.S(evidenceType.toString),
    "itemJson" -> AttributeValue.S(itemJson),
    "recordedAt" -> AttributeValue.S(recordedAt),
    DynamoContract.ContractVersionAttribute -> AttributeValue.S(QueryAuditContract.Version)
  )

object QueryEvidenceRowItem:
  val Table: DynamoTable = DynamoTable.EVIDENCE_BUNDLE

  def validate(r: QueryEvidenceRowItem): Vector[ValidationError] =
    val base =
      id("queryId", r.queryId, "token ID")(s => IdFormats.Token.matches(s)) ++
        id("evidenceId", r.evidenceId, "evidence ID")(IdFormats.EvidenceIdForm.matches) ++
        id("bundleId", r.bundleId, "evidence bundle ID")(IdFormats.EvidenceBundleIdForm.matches) ++
        instant("recordedAt", r.recordedAt) ++
        Vector(
          Option.when(r.section == null)(BlankField("section")),
          Option.when(r.evidenceType == null)(BlankField("evidenceType")),
          Option.when(r.position < 0)(InvalidField("position", "must be >= 0")),
          Option.when(
            r.section != null && r.evidenceType != null &&
              (r.section == QueryEvidenceSection.GRAPH) != r.evidenceType.isGraph
          )(InvalidField("section", "must match the evidence type (graph or semantic)"))
        ).flatten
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
        QueryAuditContract.canonicalCheck("itemJson", r.itemJson) ++
          (Wire.decode[QueryEvidence](r.itemJson) match
            case Left(es) => es
            case Right(e) =>
              Vector(
                Option.when(e.evidenceId != r.evidenceId)(
                  InvalidField("itemJson", "evidenceId differs from the sort key")
                ),
                Option.when(e.evidenceType != r.evidenceType)(
                  InvalidField("itemJson", "evidenceType differs from the item's evidenceType")
                )
              ).flatten)
    base ++ item

  def encode(
      r: QueryEvidenceRowItem
  ): Either[Vector[ValidationError], Map[String, AttributeValue]] =
    finish(Table, r.toItem, r.toItem, validate(r))

  def fromItem(
      item: Map[String, AttributeValue]
  ): Either[Vector[ValidationError], QueryEvidenceRowItem] =
    val rd = ItemReader(item)
    rd.contractVersionIs(QueryAuditContract.Version)
    val r = QueryEvidenceRowItem(
      rd.str("queryId"),
      rd.str("evidenceId"),
      rd.str("bundleId"),
      rd.enumOf("section", QueryEvidenceSection.values).getOrElse(QueryEvidenceSection.GRAPH),
      rd.int("position"),
      rd.enumOf("evidenceType", QueryEvidenceType.values)
        .getOrElse(QueryEvidenceType.METRIC_RECORD),
      rd.str("itemJson"),
      rd.str("recordedAt")
    )
    val readErrors = rd.result
    if readErrors.nonEmpty then Left(readErrors) else finish(Table, r, item, validate(r))

/** A query-evidence-bundle-v1 bundle as EvidenceBundle-table items: its header and one row per
  * evidence item (graph section first, then semantic, each in bundle order). Write `rows`, then
  * `header`.
  */
final case class QueryEvidenceBundleRows(
    header: QueryEvidenceBundleHeaderItem,
    rows: Vector[QueryEvidenceRowItem]
)

object QueryEvidenceBundleRows:
  private def canonical(record: String, json: String): Either[Vector[ValidationError], String] =
    QueryAuditContract.canonicalJson(json).left.map(m => Vector(MalformedJson(record, m)))

  /** The items of a valid bundle; Left if the bundle is invalid or any item exceeds a limit. */
  def fromBundle(
      bundle: QueryEvidenceBundle,
      recordedAt: String
  ): Either[Vector[ValidationError], QueryEvidenceBundleRows] =
    def rowsOf(
        section: QueryEvidenceSection,
        items: Vector[QueryEvidence]
    ): Either[Vector[ValidationError], Vector[QueryEvidenceRowItem]] =
      items.zipWithIndex.foldLeft[Either[Vector[ValidationError], Vector[QueryEvidenceRowItem]]](
        Right(Vector.empty)
      ) { case (acc, (e, i)) =>
        for
          done <- acc
          json <- Wire.encode(e).flatMap(canonical("QueryEvidence", _))
          row = QueryEvidenceRowItem(
            bundle.queryId,
            e.evidenceId,
            bundle.bundleId,
            section,
            i,
            e.evidenceType,
            json,
            recordedAt
          )
          _ <- QueryEvidenceRowItem.encode(row)
        yield done :+ row
      }
    for
      _ <- Wire.encode(bundle)
      provenance <- canonical("Provenance", upickle.default.write(bundle.provenance))
      graphRows <- rowsOf(QueryEvidenceSection.GRAPH, bundle.graphEvidence)
      semanticRows <- rowsOf(QueryEvidenceSection.SEMANTIC, bundle.semanticEvidence)
      header = QueryEvidenceBundleHeaderItem(
        bundle.queryId,
        bundle.schemaVersion,
        bundle.bundleId,
        bundle.graphRunId,
        bundle.graphEvidence.map(_.evidenceId),
        bundle.semanticEvidence.map(_.evidenceId),
        bundle.droppedEvidenceIds,
        bundle.queryEmbeddingInputType,
        bundle.contextTokenBudget,
        bundle.estimatedTokens,
        bundle.truncationPolicyVersion,
        provenance,
        recordedAt
      )
      _ <- QueryEvidenceBundleHeaderItem.encode(header)
    yield QueryEvidenceBundleRows(header, graphRows ++ semanticRows)

  /** Rebuilds and validates the bundle from its header and rows (in any order). Refuses a missing,
    * extra, misplaced, or foreign row, so a header without all its rows never yields a bundle.
    */
  def assemble(
      header: QueryEvidenceBundleHeaderItem,
      rows: Vector[QueryEvidenceRowItem]
  ): Either[Vector[ValidationError], QueryEvidenceBundle] =
    val headerErrors = QueryEvidenceBundleHeaderItem.validate(header)
    if headerErrors.nonEmpty then return Left(headerErrors)
    val rowErrors = rows.flatMap(QueryEvidenceRowItem.validate)
    if rowErrors.nonEmpty then return Left(rowErrors)
    def section(s: QueryEvidenceSection, expected: Vector[String]) =
      val rs = rows.filter(_.section == s).sortBy(_.position)
      val ok = rs.map(_.evidenceId) == expected && rs.map(_.position) == expected.indices.toVector
      (rs, ok)
    val (graphRows, graphOk) = section(QueryEvidenceSection.GRAPH, header.graphEvidenceIds)
    val (semanticRows, semanticOk) =
      section(QueryEvidenceSection.SEMANTIC, header.semanticEvidenceIds)
    val structural = Vector(
      Option.when(rows.exists(r => r.queryId != header.queryId || r.bundleId != header.bundleId))(
        InvalidField("rows", "every row must belong to the header's query and bundle")
      ),
      Option.when(!graphOk)(
        InvalidField("rows", "graph rows must be exactly the header's graphEvidenceIds, in order")
      ),
      Option.when(!semanticOk)(
        InvalidField(
          "rows",
          "semantic rows must be exactly the header's semanticEvidenceIds, in order"
        )
      )
    ).flatten
    if structural.nonEmpty then return Left(structural)
    def decodeAll(rs: Vector[QueryEvidenceRowItem]) =
      rs.foldLeft[Either[Vector[ValidationError], Vector[QueryEvidence]]](Right(Vector.empty)) {
        (acc, r) => for done <- acc; e <- r.evidence yield done :+ e
      }
    for
      graph <- decodeAll(graphRows)
      semantic <- decodeAll(semanticRows)
      provenance <-
        try Right(upickle.default.read[Provenance](header.provenanceJson))
        catch
          case NonFatal(e) =>
            Left(Vector(InvalidField("provenanceJson", String.valueOf(e.getMessage))))
      bundle = QueryEvidenceBundle(
        header.bundleSchemaVersion,
        header.bundleId,
        header.queryId,
        header.graphRunId,
        graph,
        semantic,
        header.queryEmbeddingInputType,
        header.contextTokenBudget,
        header.estimatedTokens,
        header.truncationPolicyVersion,
        header.droppedEvidenceIds,
        provenance
      )
      _ <- Wire.encode(bundle)
    yield bundle
