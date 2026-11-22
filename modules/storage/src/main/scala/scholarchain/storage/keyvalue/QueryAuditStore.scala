package scholarchain.storage.keyvalue

import scala.util.control.NonFatal

import scholarchain.core.runtime.{QueryAuditRecord, QueryEvidenceBundle}
import scholarchain.core.storage.*
import scholarchain.storage.{Retrier, WriteOutcome, WriteReport}

/** Result of writing one query-evidence-bundle-v1 bundle: the row writes, then the header write.
  *
  * @param rows
  *   outcomes of the evidence rows (written first).
  * @param header
  *   outcome of the header (written last); None when it was not attempted because a precheck or a
  *   row write did not succeed.
  * @param problems
  *   why the bundle was refused before any write, or why the header was skipped.
  */
final case class BundleWrite(
    rows: WriteReport,
    header: Option[WriteOutcome],
    problems: Vector[String]
):
  /** The bundle is stored in full: every row and the header are present with this content. */
  def complete: Boolean =
    problems.isEmpty && rows.failureCount == 0 && header.exists(QueryAuditStore.stored)

/** Result of [[QueryAuditStore.record]]: the bundle write (if the query has a bundle), then the
  * audit write. `audit` is None when it was not attempted.
  */
final case class QueryAuditWrite(
    bundle: Option[BundleWrite],
    audit: Option[WriteOutcome],
    problems: Vector[String]
):
  /** The audit record (and its bundle, if any) is stored in full with this content. */
  def complete: Boolean =
    problems.isEmpty && bundle.forall(_.complete) && audit.exists(QueryAuditStore.stored)

/** One stored query: its audit record and, when the record names one, its evidence bundle. */
final case class StoredQuery(audit: QueryAuditRecord, bundle: Option[QueryEvidenceBundle])

/** Port: query audit records (query-audit-v1) and their evidence bundles (query-evidence-bundle-v1)
  * in the QuerySession and EvidenceBundle tables, stored as dynamodb-query-audit-v1 items. The same
  * code runs over every [[DynamoBackend]]: the live DynamoDB backend, the in-memory fake, and the
  * local [[FileDynamoBackend]], so write and read semantics are identical everywhere.
  *
  * Write semantics:
  *   - Every item is IF_NOT_EXISTS. An identical rewrite (ignoring `recordedAt` on header and rows)
  *     is Unchanged and writes nothing; different existing content is a Conflict and is never
  *     overwritten. Nothing is ever deleted.
  *   - A bundle is written rows first (bounded batches of conditional creates), header last. The
  *     header is the commit marker: it is written only when every row is stored with this content.
  *   - Before any write, the bundle's partition is checked: a dynamodb-items-v1 evidence row (mixed
  *     contract), an unknown item, a row of another bundle, or a header with different content
  *     refuses the bundle with nothing written, so a stored bundle can never be spoiled.
  *   - [[record]] checks the audit against its bundle (`QueryAuditContract.crossCheck`), writes the
  *     bundle, and writes the audit item last, only after the bundle is complete.
  *   - A crash part-way leaves rows without a header; [[getBundle]] refuses such a partition, and
  *     writing the same bundle again finishes it (rows Unchanged, header Written).
  *
  * Read semantics: the header by GetItem on SK `bundle`, the rows by a query with the sort-key
  * prefix [[RowPrefix]] (never an unprefixed query), then `QueryEvidenceBundleRows.assemble`, which
  * refuses a missing, extra, misplaced, or foreign row.
  *
  * One writer per query ID is assumed (the workflow writes a query's audit once).
  */
final class QueryAuditStore(backend: DynamoBackend, batchSize: Int, retrier: Retrier):
  val audits: KeyValueTable[QueryAuditItem] =
    KeyValueTable(backend, ItemCodecs.queryAudit, batchSize, retrier)
  val headers: KeyValueTable[QueryEvidenceBundleHeaderItem] =
    KeyValueTable(backend, ItemCodecs.queryEvidenceHeader, batchSize, retrier)
  val rows: KeyValueTable[QueryEvidenceRowItem] =
    KeyValueTable(backend, ItemCodecs.queryEvidenceRow, batchSize, retrier)

  import QueryAuditStore.*

  private def attempt[B](op: => B): Either[String, B] =
    try Right(retrier.run(op))
    catch case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")

  private def headerKey(queryId: String) = ItemKey(queryId, QueryAuditContract.BundleHeaderKey)

  /** The raw items under the row prefix of one EvidenceBundle partition, each classified. */
  private def partitionRows(
      queryId: String,
      limit: Int
  ): Either[Vector[String], Vector[(Item, QueryAuditItemKind)]] =
    attempt(backend.query(DynamoTable.EVIDENCE_BUNDLE, queryId, Some(RowPrefix), limit)) match
      case Left(e)      => Left(Vector(e))
      case Right(items) =>
        val classified =
          items.map(i => i -> QueryAuditContract.classify(DynamoTable.EVIDENCE_BUNDLE, i))
        val unknown = classified.collect { case (_, Left(e)) => e.message }
        val v1 = classified.count(_._2 == Right(QueryAuditItemKind.EVIDENCE_ITEM_V1))
        if v1 > 0 then
          Left(
            Vector(
              s"EvidenceBundle partition $queryId is mixed: it holds $v1 dynamodb-items-v1 " +
                s"evidence row(s); a partition holds rows of one contract only"
            )
          )
        else if unknown.nonEmpty then
          Left(unknown.distinct.map(m => s"EvidenceBundle partition $queryId: $m"))
        else Right(classified.collect { case (i, Right(k)) => (i, k) })

  private def decodeRows(
      items: Vector[Item]
  ): Either[Vector[String], Vector[QueryEvidenceRowItem]] =
    val decoded = items.map(QueryEvidenceRowItem.fromItem)
    val errors = decoded.collect { case Left(es) => es.map(_.message) }.flatten
    if errors.nonEmpty then Left(errors) else Right(decoded.collect { case Right(r) => r })

  // ---- writes ----------------------------------------------------------------------------------

  /** Writes one audit record (IF_NOT_EXISTS). Rejected when the record or its item is invalid. */
  def putAudit(record: QueryAuditRecord): WriteOutcome =
    QueryAuditItem.from(record) match
      case Left(es)    => WriteOutcome.Rejected(es.map(_.message))
      case Right(item) => audits.put(item)

  /** Writes one bundle: partition precheck, rows (IF_NOT_EXISTS, bounded batches), then the header
    * (IF_NOT_EXISTS) only when every row is stored. `recordedAt` is volatile on header and rows.
    */
  def putBundle(bundle: QueryEvidenceBundle, recordedAt: String): BundleWrite =
    def refused(problems: Vector[String]) = BundleWrite(WriteReport.empty, None, problems)
    if bundle == null then refused(Vector("bundle is required"))
    else if bundle.graphEvidence != null && bundle.semanticEvidence != null &&
      bundle.allEvidence.size > MaxBundleItems
    then
      refused(
        Vector(
          s"a bundle holds at most $MaxBundleItems evidence items, got ${bundle.allEvidence.size}"
        )
      )
    else
      QueryEvidenceBundleRows.fromBundle(bundle, recordedAt) match
        case Left(es)    => refused(es.map(_.message))
        case Right(rows) => writeRows(rows)

  private def writeRows(b: QueryEvidenceBundleRows): BundleWrite =
    val queryId = b.header.queryId
    val headerItem = QueryEvidenceBundleHeaderItem.encode(b.header)
    val precheck: Either[Vector[String], Unit] =
      for
        hi <- headerItem.left.map(_.map(_.message))
        existingHeader <- attempt(
          backend.getItem(DynamoTable.EVIDENCE_BUNDLE, headerKey(queryId))
        ).left
          .map(Vector(_))
        _ <- existingHeader match
          case Some(e) if !ItemCodecs.queryEvidenceHeader.sameContent(e, hi) =>
            Left(
              Vector(
                s"EvidenceBundle $queryId already holds a different bundle header (written only if absent)"
              )
            )
          case _ => Right(())
        present <- partitionRows(queryId, DynamoBackend.MaxQueryLimit)
        _ <- {
          val foreign = present.flatMap { (item, _) =>
            item.get("bundleId").collect {
              case AttributeValue.S(id) if id != b.header.bundleId => id
            }
          }
          if foreign.nonEmpty then
            Left(
              Vector(
                s"EvidenceBundle partition $queryId holds ${foreign.size} row(s) of another bundle " +
                  s"(${foreign.distinct.head}); written only if absent"
              )
            )
          else Right(())
        }
      yield ()
    precheck match
      case Left(problems) =>
        // A different stored header or foreign rows are conflicts; anything else is a refusal.
        BundleWrite(WriteReport.empty, None, problems)
      case Right(()) =>
        val report = rows.putAll(b.rows, r => r.evidenceId)
        if report.failureCount > 0 then
          BundleWrite(
            report,
            None,
            Vector(
              s"header not written: ${report.failureCount} of ${b.rows.size} evidence row(s) " +
                "were not stored as given"
            )
          )
        else BundleWrite(report, Some(headers.put(b.header)), Vector.empty)

  /** Stores one query's audit: cross-checks the record against its bundle, writes the bundle (rows,
    * then header) with `recordedAt` = the record's `recordedAt`, then writes the audit item last.
    * Pass `None` only for a query that has no bundle (for example an early abstention); the record
    * must then name no bundle and no evidence.
    */
  def record(audit: QueryAuditRecord, bundle: Option[QueryEvidenceBundle]): QueryAuditWrite =
    if audit == null || bundle == null then QueryAuditWrite(None, None, Vector("audit is required"))
    else
      val cross = QueryAuditContract.crossCheck(audit, bundle)
      if cross.nonEmpty then QueryAuditWrite(None, None, cross.map(_.message))
      else
        val bw = bundle.map(putBundle(_, audit.recordedAt))
        if bw.exists(!_.complete) then
          QueryAuditWrite(
            bw,
            None,
            Vector("audit not written: its evidence bundle is not complete")
          )
        else QueryAuditWrite(bw, Some(putAudit(audit)), Vector.empty)

  // ---- reads -----------------------------------------------------------------------------------

  /** The audit record of `queryId` (GetItem on SK `audit`), validated; Right(None) when absent. */
  def getAudit(queryId: String): Either[Vector[String], Option[QueryAuditRecord]] =
    audits.get(ItemKey(queryId, QueryAuditContract.AuditSessionKey)).flatMap {
      case None       => Right(None)
      case Some(item) => item.record.map(Some(_)).left.map(_.map(_.message))
    }

  /** The bundle of `queryId`, assembled and validated. Right(None) when the partition holds neither
    * a header nor a row. Left when rows exist without a header (an interrupted write), when a row
    * is missing, extra, misplaced, or foreign, when the partition is mixed with dynamodb-items-v1
    * rows, or when any item fails its contract.
    */
  def getBundle(queryId: String): Either[Vector[String], Option[QueryEvidenceBundle]] =
    if queryId == null || queryId.isEmpty then Left(Vector("queryId is required"))
    else
      headers.get(headerKey(queryId)).flatMap {
        case None =>
          partitionRows(queryId, 1).flatMap { present =>
            if present.isEmpty then Right(None)
            else
              Left(
                Vector(
                  s"EvidenceBundle $queryId is incomplete: evidence rows exist without a header " +
                    "(the write stopped before the header; write the same bundle again to finish it)"
                )
              )
          }
        case Some(h) if h.itemCount > MaxBundleItems =>
          Left(Vector(s"EvidenceBundle $queryId lists ${h.itemCount} items, above $MaxBundleItems"))
        case Some(h) =>
          for
            present <- partitionRows(queryId, h.itemCount + 1)
            decoded <- decodeRows(present.map(_._1))
            bundle <- QueryEvidenceBundleRows
              .assemble(h, decoded)
              .left
              .map(es => es.map(e => s"EvidenceBundle $queryId: ${e.message}"))
          yield Some(bundle)
      }

  /** The audit record of `queryId` and the bundle it names, both validated and cross-checked.
    * Right(None) when no audit record exists.
    */
  def readQuery(queryId: String): Either[Vector[String], Option[StoredQuery]] =
    getAudit(queryId).flatMap {
      case None    => Right(None)
      case Some(a) =>
        val bundle: Either[Vector[String], Option[QueryEvidenceBundle]] =
          if a.evidenceBundleId.isEmpty then Right(None)
          else
            getBundle(queryId).flatMap {
              case None    => Left(Vector(s"audit $queryId names a bundle that is not stored"))
              case Some(b) => Right(Some(b))
            }
        bundle.flatMap { b =>
          val cross = QueryAuditContract.crossCheck(a, b)
          if cross.nonEmpty then Left(cross.map(_.message)) else Right(Some(StoredQuery(a, b)))
        }
    }

object QueryAuditStore:
  /** Sort-key prefix of every evidence row (the evidence ID form `sc:evidence:<hex>`). Row queries
    * always use it, so they never meet the header (SK `bundle`).
    */
  val RowPrefix: String = "sc:evidence:"

  /** Largest bundle this adapter writes or reads: the row query (limit itemCount + 1, to see an
    * extra row) must fit in one [[DynamoBackend.MaxQueryLimit]] query.
    */
  val MaxBundleItems: Int = DynamoBackend.MaxQueryLimit - 1

  /** An outcome that leaves the item stored with the given content. */
  def stored(o: WriteOutcome): Boolean = o == WriteOutcome.Written || o == WriteOutcome.Unchanged
